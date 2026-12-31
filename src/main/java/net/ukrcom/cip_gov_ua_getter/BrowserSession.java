/*
 * Copyright 2025 olden
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package net.ukrcom.cip_gov_ua_getter;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import java.util.Arrays;
import java.util.Map;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Спільна сесія headless-браузера на весь запуск утиліти.
 * <p>
 * Раніше {@code CGUGetter} і {@code GetPrescript} піднімали власний
 * {@link Playwright} і власний {@link Browser} на кожне звернення до сервера —
 * тобто на кожне вкладення і на кожну повторну спробу. Запуск Chromium коштує
 * секунди, тож на «холодному» запуску саме це, а не мережа, з'їдало основну
 * частину часу.
 * <p>
 * Тут браузер запускається один раз, а споживачі отримують лише нову
 * {@link Page}. Контексти створюються лениво й окремо для JSON- і
 * text-запитів, бо вони відрізняються заголовком {@code Accept}.
 * <p>
 * Сторінка віддається споживачеві вже <b>відкритою на базовому URL</b>
 * ({@link #getBaseUrl()}), а не порожньою. Це не зручність, а вимога джерела:
 * анти-бот захист {@code cip.gov.ua} видає сесійні cookie лише при
 * завантаженні звичайної сторінки сайту, і без них звернення просто
 * підвішується. Заразом сторінка опиняється на потрібному origin, тож
 * {@code fetch()} усередині неї йде як same-origin запит справжнього
 * браузера.
 * <p>
 * Це <b>не</b> вмикає паралелізм: звернення до {@code cip.gov.ua} лишаються
 * послідовними, з паузами між ними. Клас синхронізований лише щоб захистити
 * лениву ініціалізацію.
 *
 * @author olden
 */
public class BrowserSession implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(BrowserSession.class);

    private static final long NAVIGATION_TIMEOUT_MS_DEFAULT = 30_000;
    private static final long WARMUP_SETTLE_MS_DEFAULT = 1_500;

    private final String userAgent;
    private final boolean debug;
    private final String baseUrl;
    private final String warmUpUrl;
    private final double navigationTimeoutMs;
    private final long warmUpSettleMs;
    private final String hostResolverRules;

    private Playwright playwright;
    private Browser browser;
    private BrowserContext jsonContext;
    private BrowserContext textContext;

    /**
     * Конструктор класа. Одразу піднімає браузер.
     *
     * @param p - об'єкт властивостей
     */
    public BrowserSession(Properties p) {
        this.debug = p.getProperty("debug", "false").equalsIgnoreCase("true");
        this.userAgent = p.getProperty(
                "userAgent",
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36"
        ).trim();
        this.baseUrl = ConfigUtil.baseUrl(p);
        this.warmUpUrl = ConfigUtil.warmUpUrl(p);
        this.navigationTimeoutMs = ConfigUtil.positiveLong(
                p, "navigation_timeout_ms", NAVIGATION_TIMEOUT_MS_DEFAULT);
        this.warmUpSettleMs = ConfigUtil.positiveLong(
                p, "warmup_settle_ms", WARMUP_SETTLE_MS_DEFAULT);
        // Явно задане правило має пріоритет: якщо людина прибила вузол
        // руками, перевіряти щось за неї вже не треба
        String explicitRules = p.getProperty("host_resolver_rules", "").trim();
        if (!explicitRules.isEmpty()
                && !p.getProperty("edge_fallback_addresses", "").trim().isEmpty()) {
            // Обидві властивості разом — майже завжди недогляд: правило
            // прибиває адресу намертво, тож перевірка досяжності не
            // виконується взагалі, і коли CDN полагодить свій бік, утиліта
            // так і ходитиме на вручну прописаний вузол, поки його не
            // виведуть з експлуатації. Залишати варто лише fallback
            logger.warn("Both host_resolver_rules and edge_fallback_addresses are set; "
                    + "the explicit rule wins and no reachability check is performed. "
                    + "Consider keeping only edge_fallback_addresses, which is verified "
                    + "and stops being used once DNS returns a reachable address again");
        }
        this.hostResolverRules = explicitRules.isEmpty()
                ? orEmpty(EdgeProbe.resolveReachableHost(p, this.baseUrl))
                : explicitRules;
        launch();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private void launch() {
        this.playwright = Playwright.create();

        // --disable-blink-features=AutomationControlled прибирає найочевиднішу
        // ознаку керованого браузера. --host-resolver-rules прив'язує хост до
        // досяжного вузла CDN: правило або задане вручну, або знайдене
        // {@link EdgeProbe} — порожнє, поки все й так працює.
        java.util.List<String> args = new java.util.ArrayList<>(Arrays.asList(
                "--no-sandbox",
                "--disable-setuid-sandbox",
                "--disable-blink-features=AutomationControlled"));
        if (!this.hostResolverRules.isEmpty()) {
            args.add("--host-resolver-rules=" + this.hostResolverRules);
            logger.info("Using host resolver rules: {}", this.hostResolverRules);
        }

        this.browser = this.playwright.chromium().launch(new BrowserType.LaunchOptions()
                .setArgs(args)
                .setHeadless(true)
                .setChannel("chrome"));
        logger.debug("Browser session started");
    }

    /**
     * Базовий URL джерела — корінь сайту, на якому відкриваються всі сторінки.
     *
     * @return базовий URL із завершальним слешем
     */
    public String getBaseUrl() {
        return this.baseUrl;
    }

    /**
     * Нова сторінка в контексті для JSON-запитів (список розпоряджень), уже
     * відкрита на базовому URL.
     *
     * @return сторінка; закривати обов'язково
     */
    public synchronized Page newJsonPage() {
        if (jsonContext == null) {
            jsonContext = newContext("application/json, text/plain, */*");
        }
        return openOnBase(jsonContext);
    }

    /**
     * Нова сторінка в контексті для text/binary-запитів (вкладення), уже
     * відкрита на базовому URL.
     *
     * @return сторінка; закривати обов'язково
     */
    public synchronized Page newTextPage() {
        if (textContext == null) {
            textContext = newContext("text/plain, */*");
        }
        return openOnBase(textContext);
    }

    /**
     * Створює сторінку й відкриває на ній базовий URL.
     * <p>
     * Чекаємо лише на {@code DOMCONTENTLOADED}, а не на {@code LOAD}: нам
     * потрібні cookie й origin, а не повністю відмальована сторінка з усією
     * периферією. Очікування {@code LOAD} на головній сторінці — зайвий ризик
     * таймауту там, де робота вже зроблена.
     * <p>
     * Пауза після навігації дає анти-бот сенсору виконатися й виставити
     * cookie. Її тривалість — {@code warmup_settle_ms}.
     * <p>
     * Збій прогріву не кидається далі: cookie може не знадобитися, а справжнє
     * звернення все одно має власні повтори. Але в лог це пишеться — без
     * такого рядка наступна невдача знову виглядатиме безпричинною.
     *
     * @param context контекст, у якому створюється сторінка
     * @return сторінка, відкрита на базовому URL
     */
    private Page openOnBase(BrowserContext context) {
        Page page = context.newPage();
        try {
            Response response = page.navigate(this.warmUpUrl, new Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED)
                    .setTimeout(this.navigationTimeoutMs));
            page.waitForTimeout(this.warmUpSettleMs);

            // Статус перевіряємо явно: навігація, що завершилася кодом 403,
            // винятку не кидає, і сесія тихо лишилася б без cookie
            if (response != null && !response.ok()) {
                logger.warn("Warm-up page {} returned HTTP {} — anti-bot cookies may be missing",
                        this.warmUpUrl, response.status());
            } else {
                logger.debug("Page opened on warm-up URL: {}", this.warmUpUrl);
            }
        } catch (RuntimeException e) {
            logger.warn("Failed to open warm-up URL {} (anti-bot cookies may be missing): {}",
                    this.warmUpUrl, e.getMessage());
        }
        return page;
    }

    /**
     * Створює контекст із потрібним заголовком Accept, блокуванням аналітики
     * та статичних ресурсів, і — у дебаг-режимі — логуванням запитів.
     *
     * @param accept значення заголовка Accept
     * @return готовий контекст
     */
    private BrowserContext newContext(String accept) {
        if (browser == null) {
            throw new IllegalStateException("Browser session is not available (closed or failed to restart)");
        }
        // Sec-Fetch-Dest / Sec-Fetch-Mode / Sec-Fetch-Site і Sec-Ch-Ua тут
        // навмисно НЕ задаються. Це заголовки, які браузер мусить виставляти
        // сам, узгоджено з типом кожного запиту; нав'язані ззовні, вони
        // ламають fetch() усередині сторінки — Chrome відхиляє такий запит як
        // net::ERR_INVALID_ARGUMENT, і в JS це видно лише як беззмістовне
        // «TypeError: Failed to fetch». Для справжнього браузера вони зайві,
        // а для анти-бот захисту — ще й підозрілі: статичний Sec-Fetch-Site
        // не збігається з тим, що насправді робить сторінка.
        //
        // Accept-Language лишається, і це не косметика: без нього API віддає
        // HTTP 200 з порожнім масивом і x-total-count: 0 замість переліку.
        BrowserContext context = browser.newContext(new Browser.NewContextOptions()
                .setUserAgent(this.userAgent)
                .setLocale("uk-UA")
                .setExtraHTTPHeaders(Map.of(
                        "Accept", accept,
                        "Accept-Language", "uk,en-US;q=0.9,en;q=0.8,ru;q=0.7"
                )));

        context.setDefaultTimeout(this.navigationTimeoutMs);
        context.setDefaultNavigationTimeout(this.navigationTimeoutMs);

        // navigator.webdriver === true — найдешевша ознака, за якою анти-бот
        // відрізняє керований браузер від справжнього. Прибираємо до того, як
        // на сторінці виконається будь-який скрипт джерела.
        context.addInitScript(
                "Object.defineProperty(navigator, 'webdriver', { get: () => undefined });");

        // Блокуємо запити до Google Analytics і Google Tag Manager
        context.route("**/*google-analytics.com/**", route -> {
            logger.debug("Blocked Google Analytics request: {}", route.request().url());
            route.abort();
        });
        context.route("**/*googletagmanager.com/**", route -> {
            logger.debug("Blocked Google Tag Manager request: {}", route.request().url());
            route.abort();
        });

        // Блокуємо статичні ресурси (зображення, шрифти, стилі)
        context.route("**/*.{jpg,jpeg,png,svg,woff,woff2,ttf,css,gif,ico}", route -> {
            logger.debug("Blocked static resource: {}", route.request().url());
            route.abort();
        });

        // Логування запитів і відповідей у дебаг-режимі
        if (this.debug) {
            context.onRequest(request -> logger.debug("Playwright request: {} {}",
                    request.method(), request.url()));
            context.onResponse(response -> logger.debug("Playwright response: {} {} {}",
                    response.status(), response.request().method(), response.url()));
        }

        return context;
    }

    /**
     * Перезапускає браузер. Викликається між повторними спробами після
     * мережевого збою (наприклад, ERR_NETWORK_CHANGED), який міг лишити
     * контекст у непридатному стані.
     */
    public synchronized void reset() {
        logger.warn("Resetting browser session");
        shutdown();
        launch();
    }

    private void shutdown() {
        jsonContext = null;
        textContext = null;
        try {
            if (browser != null) {
                browser.close();
            }
        } catch (RuntimeException e) {
            logger.debug("Error closing browser: {}", e.getMessage());
        } finally {
            browser = null;
        }
        try {
            if (playwright != null) {
                playwright.close();
            }
        } catch (RuntimeException e) {
            logger.debug("Error closing playwright: {}", e.getMessage());
        } finally {
            playwright = null;
        }
    }

    @Override
    public synchronized void close() {
        shutdown();
        logger.debug("Browser session closed");
    }
}
