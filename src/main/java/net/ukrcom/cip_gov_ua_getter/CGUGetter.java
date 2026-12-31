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

import com.microsoft.playwright.Page;
import java.util.Map;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Клас реалізує зчитування розпоряджень щодо блокування доменів через API.
 *
 * @author olden
 */
public class CGUGetter {

    private static final Logger logger = LoggerFactory.getLogger(CGUGetter.class);
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 3000;

    protected final String urlArticles;
    protected String jsonBodyArticles;
    private final BrowserSession session;

    /**
     * Конструктор класа. Підключаємося до API і зчитуємо отримані дані,
     * формуючи з них правильний JSON, для подальшого аналізу.
     *
     * @param p - об'єкт властивостей.
     * @param session - спільна сесія браузера.
     */
    public CGUGetter(Properties p, BrowserSession session) {

        this.session = session;
        this.urlArticles = p.getProperty(
                "urlArticles",
                "https://cip.gov.ua/services/cm/api/articles?page=0&size=1000&tagId=60751"
        ).trim();

        Exception lastException = null;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                fetchArticles();
                return;
            } catch (Exception e) {
                lastException = e;
                logger.warn("Attempt {}/{} failed to fetch articles: {}", attempt, MAX_RETRIES, e.getMessage());
                if (attempt < MAX_RETRIES) {
                    // Мережевий збій міг лишити контекст непридатним — піднімаємо браузер заново
                    this.session.reset();
                    try {
                        Thread.sleep(RETRY_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        logger.error("Failed to fetch articles after {} attempts", MAX_RETRIES);
        throw new RuntimeException("Failed to fetch articles: " + lastException.getMessage(), lastException);
    }

    /**
     * Забирає перелік розпоряджень.
     * <p>
     * Запит іде через {@code fetch()} <b>усередині</b> сторінки, відкритої на
     * базовому URL джерела, а не навігацією браузера на сам API-URL. Так було
     * не завжди, і причина переходу конкретна: {@code cip.gov.ua} перейшов за
     * CDN з анти-бот захистом, який видає сесійні cookie тільки при
     * завантаженні звичайної сторінки сайту. Клієнта, що приходить одразу на
     * {@code /services/cm/api/…} без них, він не відшиває кодом помилки — він
     * його <i>підвішує</i>, і єдиним слідом лишався безпричинний
     * {@code Timeout 30000ms exceeded}. Саме так уже роками працює
     * {@link GetPrescript} для вкладень; тут це нарешті той самий шлях.
     * <p>
     * Навігації на API-URL тут немає ще й тому, що вона змушувала Chrome
     * відмальовувати мегабайт JSON у {@code <pre>} і чекати на подію
     * {@code load}, якої можна не дочекатися навіть тоді, коли відповідь уже
     * прийшла повністю.
     */
    private void fetchArticles() {
        // Сторінку видає BrowserSession уже відкритою на базовому URL —
        // з cookie анти-бот захисту й на потрібному origin
        try (Page page = this.session.newJsonPage()) {
            String script = """
                async (url) => {
                    const response = await fetch(url, {
                        method: 'GET',
                        credentials: 'same-origin',
                        headers: { 'Accept': 'application/json, text/plain, */*' }
                    });
                    return {
                        status: response.status,
                        statusText: response.statusText,
                        total: response.headers.get('x-total-count'),
                        body: await response.text()
                    };
                }
                """;

            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) page.evaluate(script, this.urlArticles);

            int status = ((Number) result.get("status")).intValue();
            String body = (String) result.get("body");
            Object total = result.get("total");

            if (status < 200 || status >= 300) {
                throw new RuntimeException("HTTP " + status + " " + result.get("statusText")
                        + " for " + this.urlArticles);
            }
            if (body == null || body.isBlank()) {
                throw new RuntimeException("Empty response body for " + this.urlArticles);
            }

            this.jsonBodyArticles = "{ \"posts\": " + body + " }";

            // Статус, розмір і x-total-count у лозі — щоб наступна відмова не
            // виглядала безпричинною. Окремий випадок: сервер відповідає 200 і
            // порожнім масивом, коли не розпізнав Accept-Language. Без цього
            // рядка таке «успішне» отримання нуля розпоряджень неможливо
            // відрізнити від справжньої відповіді.
            logger.info("Successfully fetched articles for URL: {} (HTTP {}, {} bytes, x-total-count={})",
                    this.urlArticles, status, body.length(), total == null ? "n/a" : total);
        }
    }

    /**
     * Повертає зчитаний JSON, для подальшого аналізу.
     *
     * @return
     */
    public String getJsonBody() {
        return this.jsonBodyArticles;
    }
}
