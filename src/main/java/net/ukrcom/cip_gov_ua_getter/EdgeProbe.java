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

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Пошук робочого вузла CDN перед запуском браузера.
 * <p>
 * Навіщо це потрібно. {@code cip.gov.ua} стоїть за Akamai, і той роздає
 * кілька edge-адрес із TTL близько шести секунд, тож кожен новий резолв
 * цілком законно дає іншу адресу. Біда в тому, що з конкретної мережі
 * частина цих адрес може бути <b>недосяжною</b>: маршрут обривається
 * всередині самої мережі CDN, не доходячи до вузла. Діагностика з мережі
 * провайдера в грудні 2026 показала рівно це — до {@code 23.47.124.146}
 * десять хопів і відповідь, до {@code 104.81.60.145} тим часом зовсім інший
 * маршрут, який гине на {@code 23.197.76.19}, і далі тиша.
 * <p>
 * Для утиліти це виглядало як випадковість: той самий запуск то працює, то
 * висить на 30 секунд, і жоден заголовок, таймаут чи повтор нічого не
 * змінюють — бо проблема не в тому, <i>що</i> ми надсилаємо, а в тому,
 * <i>куди</i> нас цього разу відправив резолвер.
 * <p>
 * Тому перед запуском браузера ми самі збираємо адреси хоста за кілька
 * резолвів (низький TTL якраз на руку — повторний запит дає нові варіанти),
 * перевіряємо кожну звичайним TCP-з'єднанням на 443 і першу, що відповіла,
 * передаємо Chromium через {@code --host-resolver-rules}. Жодного обходу
 * захисту тут немає: ми лише обираємо з адрес, які DNS сам і віддав, ту, до
 * якої є маршрут.
 * <p>
 * Проба навмисно не фатальна. Якщо не відповіла жодна адреса або не вдався
 * резолв — повертається {@code null}, правило не встановлюється, і браузер
 * працює як завжди. Зробити гірше, ніж «нічого не робити», ця перевірка не
 * може.
 *
 * @author olden
 */
public final class EdgeProbe {

    private static final Logger logger = LoggerFactory.getLogger(EdgeProbe.class);

    private static final long PROBE_TIMEOUT_MS_DEFAULT = 3_000;
    private static final long RESOLVE_ATTEMPTS_DEFAULT = 5;

    /**
     * Пауза між резолвами.
     * <p>
     * Має перевищувати TTL запису (у Akamai це близько шести секунд), інакше
     * всі спроби впруться в кеш резолвера й повернуть ту саму адресу —
     * тобто будуть просто змарнованим часом. Затримка відчутна лише тоді,
     * коли перша адреса виявилася недосяжною: у звичайному випадку перевірка
     * завершується після першого ж резолву.
     */
    private static final long RESOLVE_PAUSE_MS = 3_000;

    private static final int HTTPS_PORT = 443;

    private EdgeProbe() {
    }

    /**
     * Шукає досяжну адресу хоста з {@code baseUrl}.
     *
     * @param properties властивості
     * @param baseUrl базовий URL джерела
     * @return значення для {@code --host-resolver-rules} або {@code null},
     * якщо проба вимкнена, хост не розібрався чи жодна адреса не відповіла
     */
    public static String resolveReachableHost(Properties properties, String baseUrl) {
        if (!Boolean.parseBoolean(properties.getProperty("edge_probe", "true"))) {
            logger.debug("Edge probe is disabled");
            return null;
        }

        String host = hostOf(baseUrl);
        if (host == null) {
            return null;
        }

        long timeoutMs = ConfigUtil.positiveLong(
                properties, "edge_probe_timeout_ms", PROBE_TIMEOUT_MS_DEFAULT);
        long attempts = ConfigUtil.positiveLong(
                properties, "edge_probe_resolve_attempts", RESOLVE_ATTEMPTS_DEFAULT);

        // Резолв і перевірка чергуються, а не йдуть двома етапами. Так у
        // звичайному випадку — коли перша ж адреса робоча — ми витрачаємо один
        // резолв і одне TCP-з'єднання, а не чекаємо, доки збереться повний
        // набір. Доганяти решту адрес є сенс лише тоді, коли вже знайдено
        // непрацездатну: саме низький TTL дає на наступному резолві інший
        // набір, серед якого буває досяжна.
        Set<InetAddress> seen = new LinkedHashSet<>();
        List<String> unreachable = new ArrayList<>();

        for (long attempt = 0; attempt < attempts; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(RESOLVE_PAUSE_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            for (InetAddress address : resolve(host, attempt)) {
                if (!seen.add(address)) {
                    continue;
                }
                String ip = address.getHostAddress();
                if (isReachable(address, (int) timeoutMs)) {
                    if (unreachable.isEmpty()) {
                        // Перша ж адреса робоча — браузер і сам обрав би її,
                        // а зайве правило лише приховало б майбутні зміни в DNS
                        logger.debug("Edge probe: {} is reachable via {}", host, ip);
                        return null;
                    }
                    logger.info("Edge probe: pinning {} to {} — no route to {}",
                            host, ip, String.join(", ", unreachable));
                    return "MAP " + host + " " + ip;
                }
                unreachable.add(ip);
                logger.warn("Edge probe: no route to {} ({}:{} did not answer in {} ms)",
                        host, ip, HTTPS_PORT, timeoutMs);
            }
        }

        if (seen.isEmpty()) {
            logger.warn("Edge probe: failed to resolve any address for {}", host);
        } else {
            logger.warn("Edge probe: none of the {} address(es) of {} answered on port {} ({})",
                    seen.size(), host, HTTPS_PORT, String.join(", ", unreachable));
        }
        return fromFallback(properties, host, seen, (int) timeoutMs);
    }

    /**
     * Остання спроба: адреси, задані вручну в {@code edge_fallback_addresses}.
     * <p>
     * Потрібна там, де резолвер уперто віддає лише недосяжну адресу й
     * обирати просто нема з чого. У грудні 2026 саме так і було:
     * {@code getent} і {@code curl} раз за разом отримували
     * {@code 104.81.60.145}, до якої немає ходу ні через один аплінк, тоді як
     * {@code 23.47.124.146} відповідала за частки секунди.
     * <p>
     * Від {@code host_resolver_rules} це відрізняється тим, що адреса не
     * прибивається намертво: вона спершу перевіряється, а в хід іде лише тоді,
     * коли все, що дав DNS, виявилося непрацездатним. Щойно CDN полагодить
     * свій бік — резолв знову спрацює першим, і запасний перелік просто
     * перестане використовуватися, нічого не вимагаючи від людини.
     *
     * @param properties властивості
     * @param host ім'я хоста
     * @param alreadyTried адреси, які вже перевірено
     * @param timeoutMs таймаут з'єднання
     * @return правило для {@code --host-resolver-rules} або {@code null}
     */
    private static String fromFallback(Properties properties, String host,
            Set<InetAddress> alreadyTried, int timeoutMs) {
        String raw = properties.getProperty("edge_fallback_addresses", "").trim();
        if (raw.isEmpty()) {
            logger.warn("Edge probe: no edge_fallback_addresses configured for {} — "
                    + "leaving resolution to the browser", host);
            return null;
        }

        for (String candidate : raw.split(",")) {
            String ip = candidate.trim();
            if (ip.isEmpty()) {
                continue;
            }
            InetAddress address;
            try {
                address = InetAddress.getByName(ip);
            } catch (UnknownHostException e) {
                logger.warn("Edge probe: invalid edge_fallback_addresses entry '{}': {}",
                        ip, e.getMessage());
                continue;
            }
            if (alreadyTried.contains(address)) {
                continue;
            }
            if (isReachable(address, timeoutMs)) {
                logger.info("Edge probe: pinning {} to fallback address {} — "
                        + "nothing DNS returned was reachable", host, ip);
                return "MAP " + host + " " + ip;
            }
            logger.warn("Edge probe: fallback address {} for {} is not reachable either", ip, host);
        }

        logger.warn("Edge probe: no reachable fallback address for {} — "
                + "leaving resolution to the browser", host);
        return null;
    }

    /**
     * Один резолв імені. Невдача не фатальна — наступна спроба може вдатися.
     *
     * @param host ім'я хоста
     * @param attempt номер спроби, лише для повідомлення в лозі
     * @return знайдені адреси; порожній масив, якщо резолв не вдався
     */
    private static InetAddress[] resolve(String host, long attempt) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            logger.debug("Edge probe: resolve attempt {} for {} failed: {}",
                    attempt + 1, host, e.getMessage());
            return new InetAddress[0];
        }
    }

    /**
     * Перевіряє, чи встановлюється TCP-з'єднання з адресою на порт 443.
     *
     * @param address адреса
     * @param timeoutMs таймаут з'єднання
     * @return true, якщо з'єднання встановилося
     */
    private static boolean isReachable(InetAddress address, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, HTTPS_PORT), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Витягує ім'я хоста з URL.
     *
     * @param url URL
     * @return ім'я хоста або {@code null}, якщо розібрати не вдалося
     */
    private static String hostOf(String url) {
        try {
            String host = new URI(url).getHost();
            if (host == null) {
                logger.debug("Edge probe: no host in {}", url);
            }
            return host;
        } catch (URISyntaxException e) {
            logger.debug("Edge probe: cannot parse {}: {}", url, e.getMessage());
            return null;
        }
    }
}
