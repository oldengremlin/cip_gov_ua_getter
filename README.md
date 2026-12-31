# cip.gov.ua-getter

## Що ми тут робимо?

Читаємо та аналізуємо розпорядження НЦУ, адже є розпорядження НКРЗІ, яке зобов’язує провайдерів щоденно моніторити та виконувати розпорядження НЦУ.

На виході формуємо з текстових даних список доменів, які блокуються на рівні DNS. Утиліта завантажує розпорядження через API, обробляє вкладення (TXT, PDF), валідує домени та формує `blocked.result.txt` із актуальними доменами для блокування.

Починаючи з версії 3.0, утиліта також парсить перелік сервісів держави-агресора з `webportal.nrada.gov.ua` — ще одного сайту НЦУ, — додаючи відповідні домени до `blocked.result.txt`.

Починаючи з версії 3.2, додано парсинг рішень щодо блокування «ПлейСіті» — PDF-файлів, що публікуються на `nkek.gov.ua`. Підтримка `file:`-посилань дозволяє завантажувати PDF-списки без прив'язки до конкретного URL.

## Чого хотілося б?

Хотілося б, щоб НЦУ надало нормальний API для:

- Актуального списку доменів для блокування на рівні DNS.
- Списку AS для блокування на рівні BGP.
- Списку IPv4 та IPv6 для блокування на рівні L3.

Поки що кожен провайдер змушений вигадувати свій велосипед, а НКРЗІ лише каже: "Є розпорядження — виконуйте!" Як? Ну, це вже ваші проблеми… 😅

## Про проект

`cip_gov_ua_getter` — консольна утиліта для збору розпоряджень про блокування доменів із сайту cip.gov.ua. Вона:

- Завантажує розпорядження через API (`articles` та `attachment/download`).
- Кешує вкладення локально в папці `PRESCRIPT`.
- Валідує домени, обробляє гомогліфи та пропускає IP-адреси.
- Формує список заблокованих доменів у `blocked.result.txt` (атомарний запис — без ризику пошкодження файлу).
- Підтримує дебаг-режим для детальних логів.
- Парсить перелік сервісів держави-агресора з `webportal.nrada.gov.ua` — НЦУ (з версії 3.0); кеш PDF має термін придатності й оновлюється автоматично (з версії 3.2.1).
- Парсить рішення щодо «ПлейСіті» з PDF-файлів за списком URL (`urlPdfs`), у т.ч. з `file:`-посилань (з версії 3.2).
- Стійкий до мережевих збоїв: автоматичні повтори запитів, ізоляція збоїв між парсерами.

### Можливості

- **Парсинг сервісів держави-агресора (НЦУ)**: Витягує домени з PDF на `webportal.nrada.gov.ua` і додає їх до `blocked.result.txt`. Локальний кеш PDF придатний `AggressorServices_max_age_hours` годин (типово 24), далі — автоматичне оновлення; якщо сервер недоступний, використовується наявна застаріла копія (без падіння джерела).
- **Парсинг рішень щодо «ПлейСіті»**: Завантажує та обробляє PDF за списком URL із властивості `urlPdfs`. Підтримує `file:/path/to/list.txt` для читання URL зі зовнішнього файлу (рядки з `#` — коментарі, `~` розгортається в домашню директорію).
- **Продуктивність**: ~6 секунд для запусків із локальним кешем, ~30-35 хвилин для першого запуску (залежить від мережі та кількості вкладень).
- **Стійкість до збоїв**: Автоматичні повтори запитів (`CGUGetter` — 3 спроби, `GetPrescript` — 5 спроб). Збій одного парсера не зупиняє обробку інших. Некоректний рядок у `ban_keywords`/`unban_keywords` не ламає весь запуск.
- **Безпечний запис**: `blocked.result.txt`, PDF-файли та кешовані вкладення записуються атомарно (через тимчасовий файл + rename), що виключає пошкодження при аварійному завершенні. Завантажені PDF додатково перевіряються за сигнатурою `%PDF-`.
- **Блокування непотрібних ресурсів**: Ігноруються `.jpg`, `.jpeg`, `.png`, `.svg`, `.woff2`, `.css`, Google Analytics і Google Tag Manager для швидшого завантаження.
- **Гнучке логування**: Режим `-d` для дебаг-логів, чисті логи на `INFO` за замовчуванням.
- **Валідатор доменів**: Перевірка через `commons-validator`, обробка гомогліфів із `icu4j`. Публічні суфікси (`com.ua`, `kiev.ua`, `co.uk`) ніколи не потрапляють у результат — заблокувати такий запис означало б покласти цілу зону. Службові префікси (`www`, `ftp`, `mail`, …) зрізаються незалежно від того, яким шляхом домен потрапив у перелік — зокрема й із вхідних файлів `blocked`.
- **Кешування**: Локальні файли зменшують кількість запитів до API.
- **Конфігурація**: Налаштування через `cip.gov.ua.properties` (шляхи, User-Agent, вхідні/вихідні файли, URL сервісів агресора).

## Архітектура

### Загальний потік виконання

```mermaid
flowchart TD
    Start(["main(args)"]) --> Init["Ініціалізація:<br/>аргументи, cip.gov.ua.properties,<br/>ban/unban_keywords"]
    Init --> BaseList["BlockedObjects.getBlockedDomainNames()<br/>читає базові списки з файлів blocked"]

    subgraph Prescripts ["processPrescripts() — розпорядження НЦУ"]
        direction TB
        Session["BrowserSession<br/>один Chromium на весь етап"] --> CGU["CGUGetter<br/>JSON зі списком розпоряджень<br/>(до 3 повторів)"]
        CGU --> CGUOk{"Отримано?"}
        CGUOk -- "так" --> Posts["Для кожного поста (послідовно):<br/>фільтр за ban/unban_keywords →<br/>для кожного вкладення GetPrescript →<br/>DomainValidatorUtil"]
    end

    BaseList --> Session
    CGUOk -- "ні, після 3 спроб" --> Abort["Перервати запуск.<br/>storeState() НЕ викликати —<br/>лишити попередній результат недоторканим"]
    Posts --> Isolated

    subgraph Isolated ["Ізольовані джерела (збій одного не зупиняє інші)"]
        direction LR
        Aggr["AggressorServicesParser<br/>webportal.nrada.gov.ua (НЦУ)<br/>кеш із TTL 24 год"] --> Nkek["PlaycityParser<br/>«ПлейСіті» за urlPdfs<br/>кеш назавжди"]
    end

    Isolated --> Store["BlockedObjects.storeState()<br/>атомарний запис blocked.result.txt"]
    Store --> Missed["storePossiblyMissedDomains()<br/>дорадчі кандидати мінус усе відоме<br/>→ possible_missed_domains.txt"]
    Missed --> End(["Кінець"])
```

Два ключові рішення для стійкості видно прямо на діаграмі:

- Якщо не вдалося отримати сам перелік розпоряджень (`CGUGetter`) — запуск переривається, а `storeState()` свідомо **не** викликається, щоб не перезаписати робочий `blocked.result.txt` неповними даними.
- `AggressorServicesParser` і `PlaycityParser` ізольовані одне від одного і від решти потоку: збій одного джерела не заважає обробити інше й зберегти результат.

### Структура класів

```mermaid
classDiagram
    class Cip_gov_ua_getter {
        <<orchestrator>>
        +main(args) void
        -processPrescripts()
        -processPost()
        -processAttachment()
        -collectFrom(name, factory, bo)
        -setFileDate(file, dateStr)
    }

    class BrowserSession {
        <<AutoCloseable>>
        -Browser browser
        -BrowserContext jsonContext
        -BrowserContext textContext
        +newJsonPage() Page
        +newTextPage() Page
        +reset() void
        +close() void
    }

    class CGUGetter {
        -String urlArticles
        +CGUGetter(prop, session)
        +getJsonBody() String
    }

    class ParseCGUArticlesJson {
        -JSONArray posts
        +getPosts() JSONArray
    }

    class GetPrescript {
        -String id
        -String bodyPrescript
        -Path storePrescriptTo
        +getPrescriptFrom() GetPrescript
        +storePrescriptTo() GetPrescript
        +getBodyPrescript() String[]
        +setOrigFileName(name) GetPrescript
        +isLocalRead() boolean
    }

    class AbstractPDFParser {
        <<abstract>>
        #Path manualDir
        #String sourceDomain
        +parse()* Set~BlockedDomain~
        #downloadPdf(url, path, maxAge)
        #downloadAndExtractAll(targets, maxAge) Set~BlockedDomain~
        #extractDomainsFromPDF(path) Set~BlockedDomain~
        #createTrustAllSslSocketFactory() SSLSocketFactory
        +storePossiblyMissedDomains(known)$ void
    }

    class AggressorServicesParser {
        -String primaryPdfName
        -Duration maxAge
        +parse() Set~BlockedDomain~
        -findPdfUrl(url) String
    }

    class PlaycityParser {
        -String[] urlPdfs
        +parse() Set~BlockedDomain~
    }

    class DomainValidatorUtil {
        <<utility>>
        +validateDomain(...)$ Set~String~
    }

    class BlockedObjects {
        -TreeSet~BlockedDomain~ blockedDomains
        +getBlockedDomainNames() BlockedObjects
        +addBlockedDomainName(bd) boolean
        +getKnownDomainNames() TreeSet~String~
        +storeState() BlockedObjects
    }

    note for BlockedObjects "addBlockedDomainName — єдина точка входу в сховище:<br/>зрізає службовий префікс і відмовляє публічному суфіксу,<br/>незалежно від джерела домену"

    class BlockedDomain {
        <<immutable>>
        -String domainName
        -boolean isBlocked
        -LocalDateTime dateTime
        +getDomainName() String
        +getIsBlocked() boolean
        +getDateTime() LocalDateTime
    }

    class BlockedDomainComparator {
        +compare(d1, d2) int
    }

    AbstractPDFParser <|-- AggressorServicesParser
    AbstractPDFParser <|-- PlaycityParser
    AbstractPDFParser ..> DomainValidatorUtil : використовує
    GetPrescript ..> DomainValidatorUtil : використовує

    Cip_gov_ua_getter --> BrowserSession : створює
    Cip_gov_ua_getter --> BlockedObjects : створює
    Cip_gov_ua_getter --> CGUGetter : створює
    Cip_gov_ua_getter --> ParseCGUArticlesJson : створює
    Cip_gov_ua_getter --> GetPrescript : створює
    Cip_gov_ua_getter --> AggressorServicesParser : створює
    Cip_gov_ua_getter --> PlaycityParser : створює

    CGUGetter --> BrowserSession : використовує
    GetPrescript --> BrowserSession : використовує

    BlockedObjects o-- BlockedDomain : містить
    BlockedObjects ..> BlockedDomainComparator : сортує через
    BlockedDomainComparator ..> BlockedDomain : порівнює
```

`AbstractPDFParser` — спільна база для обох PDF-парсерів: завантаження з
per-connection SSL bypass, атомарний запис, паралельний конвеєр
завантаження+розбору. `AggressorServicesParser` і `PlaycityParser`
відрізняються лише тим, *звідки* беруть перелік PDF і чи має кеш термін
придатності (`Duration maxAge`).

### Паралельна обробка PDF

`AbstractPDFParser.downloadAndExtractAll()`, якою користуються обидва
PDF-парсери, якщо документів декілька (наприклад, кілька рішень щодо
«ПлейСіті» за один запуск) — кожен проходить власний конвеєр «завантажити →
розібрати» на віртуальних потоках JDK 21, без бар'єра між фазами:

```mermaid
flowchart LR
    In["Map&lt;URL, Path&gt; targets<br/>(один запис на PDF)"] --> Fan["Executors.newVirtualThreadPerTaskExecutor()<br/>по одному завданню на кожен PDF"]

    subgraph Task ["Завдання для одного PDF (так виконує кожен із targets.size() віртуальних потоків)"]
        direction TB
        D1{"Семафор завантаження<br/>DOWNLOAD_PERMITS = 3"}
        D1 -->|acquire| D2["downloadPdf()<br/>мережа: HTTP(S) або кеш"]
        D2 --> D3["release"]
        D3 --> P1{"Семафор розбору<br/>PARSE_PERMITS = 12"}
        P1 -->|acquire| P2["extractDomainsFromPDF()<br/>PDFBox + регекс, CPU-bound"]
        P2 --> P3["release"]
    end

    Fan --> Task
    P3 --> Out["Future&lt;Set&lt;BlockedDomain&gt;&gt;"]
    Out --> Join["Основний потік: послідовно future.get()<br/>і об'єднує в один TreeSet"]
```

Дві окремі квоти обмежують навантаження незалежно одна від одної: не
більш як 3 одночасних мережевих завантаження (джерела — держсайти, більше
не потрібно) і не більш як 12 одночасних розборів PDFBox (обмежено
пам'яттю — документ тримається в купі повністю). Збій одного файлу
логується й не зупиняє решту конвеєрів.

## Встановлення

1. **Вимоги**:

   - Java 21+.
   - Maven 3.6+.
   - ~2 ГБ RAM (для Playwright).
   - Debian 11+ або інша ОС із підтримкою Chromium.

2. **Клонування репозиторію**:

   ```bash
   git clone https://github.com/oldengremlin/cip_gov_ua_getter.git
   cd cip_gov_ua_getter
   ```

3. **Встановлення залежностей**:

   ```bash
   mvn clean install
   ```

4. **Створення конфігурації**: Створіть файл `cip.gov.ua.properties` у корені проекту. Приклад:

   ```properties
   urlArticles=https://cip.gov.ua/services/cm/api/articles?page=0&size=1000&tagId=60751
   urlPrescript=https://cip.gov.ua/services/cm/api/attachment/download?id=
   blocked=blocked.txt;blocked.ncu
   blocked_result=blocked.result.txt
   store_prescript_to=./PRESCRIPT
   userAgent=Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36
   # Сторінка, на якій прогрівається сесія браузера (корінь сайту віддає 403)
   urlWarmUp=https://cip.gov.ua/ua/news
   navigation_timeout_ms=30000
   warmup_settle_ms=1500
   urlAggressorServices=https://webportal.nrada.gov.ua/perelik-servisiv-derzhavy-agresora/#perelik
   AggressorServices_SOURCE_DOMAIN=webportal.nrada.gov.ua
   AggressorServices_PRIMARY_PDF_NAME=Perelik.#450.2023.07.06.pdf
   AggressorServices_prescript_to=./PRESCRIPT/MANUAL
   AggressorServices_max_age_hours=24
   # URL PDF-файлів рішень щодо «ПлейСіті»: прямі https:// через кому або file:/path/to/list.txt
   urlPdfs=file:~/domains.txt
   SERVICE_SUBDOMAINS=www,ftp,mail,api,blog,shop,login,admin,web,secure,m,mobile,app,dev,test,m
   ban_keywords=блокування|обмеження доступу|реалізацію.*обмежувальних
   unban_keywords=розблокування|припинення тимчасового
   max_file_size_bytes=10485760
   # Хости, де дозволено обхід перевірки TLS (типово лише nrada)
   ssl_bypass_hosts=webportal.nrada.gov.ua
   ```

## Використання

1. **Збірка JAR**:

   ```bash
   mvn clean package
   ```

2. **Запуск утиліти**:

   - Звичайний режим:

     ```bash
     java -jar target/cip_gov_ua_getter-3.6.0-all.jar
     ```

   - Дебаг-режим:

     ```bash
     java -jar target/cip_gov_ua_getter-3.6.0-all.jar -d
     ```

3. **Результати**:

   - Вкладення зберігаються в `store_prescript_to` (наприклад, `./PRESCRIPT`).
   - Список доменів, включно з сервісами агресора, — у `blocked.result.txt`.
   - Логи — у `logs/cip_gov_ua_getter.log`.

### Приклад вихлопу

- `blocked.result.txt`:

  ```
  example.com
  test.org
  xn--80ak6aa92e.com
  aggressor-service.ru
  ```

- Лог із `-d`:

  ```
  2026-08-11 10:00:00 INFO  n.u.cip_gov_ua_getter.GetPrescript - Fetching prescript for ID 68502 from server
  2026-08-11 10:00:00 DEBUG n.u.cip_gov_ua_getter.BrowserSession - Blocked static resource: https://cip.gov.ua/content/css/loading.css
  2026-08-11 10:00:00 INFO  n.u.c.AbstractPDFParser - Downloaded fresh PDF: /home/olden/.../MANUAL/Perelik.#450.2023.07.06.pdf
  2026-08-11 10:00:01 INFO  n.u.cip_gov_ua_getter.BlockedObjects - Successfully stored blocked domains to blocked.result.txt
  ```

### Конфігурація логування

Логи виводяться в консоль і зберігаються в `logs/cip_gov_ua_getter.log` з щоденною ротацією (30 днів). Налаштування логування задаються в `src/main/resources/logback.xml`. Основні особливості:

- Рівень `INFO` за замовчуванням: чисті логи без зайвих деталей.
- Режим `-d` вмикає рівень `DEBUG` для пакету `net.ukrcom.cip_gov_ua_getter` — ідеально для діагностики.
- Надлишкові дебаг-повідомлення від PDFBox/FontBox прибрано (залишаємо лише важливе!).

Щоб змінити шлях до логів або період ротації, відредагуйте `logback.xml`. Наприклад, змініть `<file>logs/cip_gov_ua_getter.log</file>` на потрібний шлях.

**Створення конфігурації**: Створіть файл `cip.gov.ua.properties` у корені проекту. Приклад із поясненнями:

```
# URL для API зі списком розпоряджень
urlArticles=https://cip.gov.ua/services/cm/api/articles?page=0&size=1000&tagId=60751

# URL для завантаження вкладень
urlPrescript=https://cip.gov.ua/services/cm/api/attachment/download?id=

# Вхідні файли з доменами (через ; для кількох файлів)
blocked=blocked.txt;blocked.ncu

# Вихідний файл із результуючим списком доменів
blocked_result=blocked.result.txt

# Папка для збереження вкладень
store_prescript_to=./PRESCRIPT

# HTTP User-Agent для запитів (імітує браузер)
userAgent=Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Safari/537.36

# Базовий URL джерела. Якщо не задано — виводиться зі схеми й хоста urlArticles
#urlBase=https://cip.gov.ua/

# Сторінка, на якій «прогрівається» сесія браузера перед зверненням до API.
# Навмисно не корінь сайту: https://cip.gov.ua/ і /ua віддають 403 (причому
# закешовану на CDN), а /ua/news — звичайні 200. Прогрів потрібен, бо CDN
# джерела видає сесійні cookie тільки при завантаженні звичайної сторінки;
# запит, що приходить одразу на /services/cm/api/…, просто підвисає
urlWarmUp=https://cip.gov.ua/ua/news

# Таймаут навігації й очікувань Playwright, мс
navigation_timeout_ms=30000

# Пауза після завантаження сторінки прогріву — щоб анти-бот сенсор
# встиг виконатися й виставити cookie, мс
warmup_settle_ms=1500

# Аварійний важіль: прибити резолвінг хоста до конкретного вузла CDN,
# коли до решти немає маршруту. Формат — як у Chromium.
# Якщо задано, автоматична проба (edge_probe) не виконується
#host_resolver_rules=MAP cip.gov.ua 23.47.124.137

# Автоматичний пошук досяжного вузла CDN перед запуском браузера.
# Akamai роздає кілька edge-адрес із TTL близько шести секунд, і якщо до
# частини з них немає маршруту, запуск то працює, то висить — залежно від
# того, яку адресу цього разу дав резолвер. Проба перевіряє адреси звичайним
# TCP-з'єднанням на 443 і прив'язує браузер до першої досяжної.
# Коли перша ж адреса робоча, нічого не прив'язується
edge_probe=true
edge_probe_timeout_ms=3000
edge_probe_resolve_attempts=5

# Запасні адреси на випадок, коли резолвер уперто віддає лише недосяжну.
# Перевіряються так само, як і все інше, і йдуть у хід лише тоді, коли жодна
# адреса з DNS не відповіла. На відміну від host_resolver_rules, нічого не
# прибивають намертво: щойно CDN полагодить свій бік, резолв знову спрацює
# першим і цей перелік перестане використовуватися
#edge_fallback_addresses=23.47.124.146,23.47.124.137

# URL для парсингу сервісів держави-агресора
urlAggressorServices=https://webportal.nrada.gov.ua/perelik-servisiv-derzhavy-agresora/#perelik

# Домен джерела для відносних PDF-посилань
AggressorServices_SOURCE_DOMAIN=webportal.nrada.gov.ua

# Ім'я PDF-файлу для сервісів агресора
AggressorServices_PRIMARY_PDF_NAME=Perelik.#450.2023.07.06.pdf

# Папка для збереження PDF
AggressorServices_prescript_to=./PRESCRIPT/MANUAL

# Термін придатності кешу PDF агресора, у годинах. Сайт nrada.gov.ua оновлює
# перелік по-різному — інколи під новим іменем файлу, інколи вміст під тим
# самим — тож кеш за фіксованим іменем без цього застаріває назавжди. Якщо
# сервер недоступний під час оновлення — джерело не провалюється,
# використовується наявна застаріла копія (WARN у лог)
AggressorServices_max_age_hours=24

# URL PDF-файлів рішень щодо «ПлейСіті»: прямі посилання через кому або file:/шлях/до/файлу
# У файлі — по одному URL на рядок; рядки з # ігноруються; ~ → домашня директорія
# Приклади:
#   urlPdfs=https://nkek.gov.ua/...pdf,https://nkek.gov.ua/...pdf
#   urlPdfs=file:~/domains.txt
#   urlPdfs=file:/home/user/nkek_pdfs.txt,https://nkek.gov.ua/extra.pdf
urlPdfs=file:~/domains.txt

# Субдомени для видалення (через кому).
# Зрізаються лише тоді, коли після цього лишається реєстрований домен:
# www.foo.com.ua -> foo.com.ua, але shop.com.ua лишається як є, бо com.ua —
# публічний суфікс, а не сайт
SERVICE_SUBDOMAINS=www,ftp,mail,api,blog,shop,login,admin,web,secure,m,mobile,app,dev,test

# Хости, для яких дозволено обхід перевірки TLS-сертифіката, через кому.
# Потрібен лише через некоректний ланцюжок на webportal.nrada.gov.ua.
# Розширювати цей перелік без потреби небезпечно: на дозволених хостах
# перевірка сертифіката повністю вимикається після першої SSL-помилки
ssl_bypass_hosts=webportal.nrada.gov.ua
```

### Як працює валідація доменів

Утиліта ретельно перевіряє кожен домен, щоб гарантувати коректність списку для блокування:

- **Очищення**: Видаляються протоколи (`https://`, `ftp://`), службові субдомени (`www`, `mail` тощо — перелік у `SERVICE_SUBDOMAINS`), шляхи (`/path`), порти (`:8080`) та параметри (`?key=value`). Субдомен зрізається лише тоді, коли після цього лишається реєстрований домен: `www.com.ua` так і лишиться, бо `com.ua` — публічний суфікс. Зрізання застосовується ще раз після евристичного відновлення склеєного імені — інакше `www.ivi.ruhtpps` дало б `www.ivi.ru` замість зони `ivi.ru`, бо в момент першої спроби TLD ще зіпсований і перевірка на публічний суфікс не бачить реєстрованого домену.
- **Перевірка довжини**: Домени довші за 255 символів відкидаються (до і після Punycode).
- **Валідація TLD**: Використовується `commons-validator` для перевірки доменів верхнього рівня.
- **Обробка гомогліфів**: Нелатинські символи (наприклад, кирилиця) нормалізуються через `icu4j` (`SpoofChecker`) і конвертуються в Punycode (`IDN.toASCII`).
- **Фільтрація IP**: IP-адреси пропускаються, адже нас цікавлять лише домени.
- **Кешування**: Використовується `ConcurrentHashMap` для швидкої обробки гомогліфів.
- **Евристичне відновлення склеєних доменів**: `prepareDocument` прибирає переноси рядків у тексті PDF, тож кінець одного домену інколи злипається з сусіднім текстом. Обидві евристики спрацьовують **лише як фолбек** після невдачі звичайної валідації й обов'язково перевалідовують відновлений кандидат тим самим повним ланцюжком перевірок (публічний суфікс → IDN → TLD), тому гірше, ніж «нічого не робити», не буде ніколи:
  - **склеювання зі схемою наступного посилання** (`hd.muvee.me` + `https://...` → `hd.muvee.mehttps`): якщо хвіст — це `http`, `https`, `ftp` або `htpps` (підтверджений варіант `https` з переставленими літерами — артефакт шрифту в PDF), він прибирається;
  - **склеювання з номером наступного рядка таблиці** (`kinogo.ga` + `13.` + `Kinokrad` → `kinogo.ga13.kinokrad`): перебираються всі позиції `\d+.` усередині імені та береться найдовший префікс, що самостійно пройде валідацію (номер на самому початку — `77.muvee` — не рахується: це не склеювання, а сам номер рядка).

  Обидві пишуть однаковий за формою рядок логу, тож усі відновлення легко зібрати одним `grep`:

  ```bash
  grep "heuristically recovered from" logs/cip_gov_ua_getter.log
  ```

  Справді биті фрагменти без приліпленого хвоста (`77.muvee`) лишаються позначені як `Invalid IDN domain`, як і мають.

- **Дорадчий список кандидатів (`possible_missed_domains.txt`)**: під час розбору кожного PDF утиліта ще раз проходить той самий текст **іншою** стратегією об'єднання рядків (перенос → пробіл, замість видалення). Наприкінці запуску, коли відомі домени зібрані з **усіх** джерел, зі знайденого віднімається все вже відоме — і в файл потрапляє лише справді нове. Це **пропозиції для людини**, а не блокування: у `blocked.result.txt` вони не потрапляють ніколи. Детальніше — у FAQ нижче.

Результат: чистий список валідних доменів у `blocked.result.txt`, готовий для DNS-блокування.

## Нотатки для розробників

- **Залежності**:

  - Playwright 1.58.0 (Apache License 2.0)
  - commons-validator 1.10.1 (Apache License 2.0)
  - icu4j 78.2 (Unicode License)
  - logback-classic 1.5.32 (EPL 1.0/LGPL 2.1)
  - json 20251224 (JSON License)
  - pdfbox 3.0.6 (Apache License 2.0)
  - jsoup 1.22.1 (MIT License)
  - guava 33.4.8-jre (Apache License 2.0) — заради `InternetDomainName` з Public Suffix List

- **Логіка роботи**:

  - `CGUGetter`: Завантажує JSON із розпорядженнями (3 автоматичні повтори при збої).
  - `GetPrescript`: Завантажує/читає вкладення, валідує домени (5 повторів).
  - `AggressorServicesParser`: Парсить PDF із сервісами держави-агресора — сайт НЦУ (`webportal.nrada.gov.ua`). Обирає найновіший документ за датою в посиланні. Кеш PDF оновлюється за віком (`AggressorServices_max_age_hours`), а не назавжди — на відміну від `GetPrescript` і `PlaycityParser`, де кожен документ незмінний.
  - `PlaycityParser`: Парсить PDF-рішення щодо «ПлейСіті» за списком URL із `urlPdfs`; підтримує `file:` для читання URL зі зовнішнього файлу.
  - `BlockedObjects`: Формує список заблокованих доменів, записує атомарно.
  - `BlockedDomain`/`BlockedDomainComparator`: Зберігає та сортує домени.
  - `AtomicFiles`: Спільний атомарний запис (тимчасовий файл + rename).
  - `ConfigUtil`: Спільний і кешований розбір конфігурації для класів, що створюються сотні разів за запуск.

- **Майбутні ідеї**:

  - Кешування JSON для зменшення запитів до API.
  - Паралельна обробка вкладень (з обережністю через ризик блокування).
  - Додавання підтримки `.woff`, `.ttf` до блокування ресурсів.

- **Посилання для вивчення**:

  - Jackson JSON Parser
  - JSON Parsing in Java

## Відомі проблеми

- Перший запуск може тривати ~30-35 хвилин через завантаження всіх вкладень.
- Потрібна стабільна мережа, інакше запити можуть завершитися помилкою (записуються в `failed_ids.txt`).
- Debian 11 видає попередження про застарілий WebKit. Рекомендується оновити ОС.
- **Частина записів у PDF лишається `Invalid IDN domain` — і це нормально.** На «Переліку» НЦУ станом на 20.08.2026 (56 сторінок, 924 валідні домени) таких записів 42, з них:
  - **40 — шум заголовків нумерованого списку**: `9.baskino`, `16.kionhttps`, `31.показzpokazz` — це номер рядка таблиці, зліплений із назвою сервісу, а не домен. Справжні домени тих самих рядків утиліта бере окремо, тож нічого не втрачається; `Invalid` тут — правильний результат, і «виправляти» його не треба;
  - **1 — злипання з фрагментом URL рішення**: `kinogo.animedir.netnatsionalnoyi` (хвіст — транслітерований шматок адреси рішення). Вузької евристики для цього немає: слаги — довільні транслітеровані українські фрази. Такі випадки натомість спливають у `possible_missed_domains.txt` (тут — як `kinogo.animedir.net`);
  - **1 — уламок назви сервісу з сусідньої колонки**: `mиpфильм.нe`. У таблиці «Переліку» ліва колонка містить назву (`MIRFILM.NET (МирФильм.нет)` з логотипом), права — власне перелік адрес. Це уламок кириличної назви з лівої колонки — з мішаниною латиниці й кирилиці від вбудованого шрифту та обрізаним TLD. Домени цього сервісу беруться з правої колонки повністю (`mirfilm.net`, `go.`, `see.`, `sek.`, `set.` та ще п'ять субдоменів з інших рядків), тож `Invalid` тут — знову правильний результат: ловити назви з колонки назв утиліта не мусить.

- **Склеювання, яке не псує валідності, лишається в результаті — і це свідоме рішення, не недогляд.** Евристики бачать склеєне ім'я лише тоді, коли воно завалило валідацію. Коли ж номер рішення чи сусідній текст злипається з доменом і дає синтаксично коректний субдомен (`53-06-1253.mirfilm.net`), воно мовчки проходить у `blocked.result.txt`. Ціна цього — зайвий субдомен зони, яка й так блокується цілком: він нічого не додає й нічого не ламає. Ціна «виправлення» — евристика, що на власний розсуд відкидає валідні субдомени, а серед них повно законних цілей блокування (`hd.baskino.website`, `go.mirfilm.net`). Тому лишаємо як є: менше зло обране навмисно. **Не «оптимізувати».**

### FAQ

**Чому перший запуск такий довгий?**  
Перший запуск завантажує всі вкладення з API cip.gov.ua, що може зайняти 30-35 хвилин залежно від мережі. Наступні запуски використовують локальний кеш (`PRESCRIPT`) і виконуються за ~6 секунд.

**Як перевірити, які домени додалися?**  
Відкрийте `blocked.result.txt` — там список валідних доменів. У дебаг-режимі (`-d`) логи в `logs/cip_gov_ua_getter.log` покажуть деталі валідації.

**Що робити, якщо API не відповідає?**  
Утиліта автоматично повторює запит: `CGUGetter` — 3 рази з паузою 3 с, `GetPrescript` — 5 разів із випадковою паузою 1–6 с. Якщо всі спроби вичерпані — ID записується в `failed_ids.txt`. Перевірте мережу та спробуйте повторний запуск; наступний раз для вже завантажених файлів використається локальний кеш.

**Що таке `possible_missed_domains.txt` і чи треба щось із ним робити?**  
Це **дорадчий** список — те, що знайшов додатковий (не авторитетний) прохід по тексту PDF і чого **немає серед уже відомих доменів**: ані в результаті, ані у вхідних файлах `blocked`, ані серед розблокованих. У `blocked.result.txt` ці домени не потрапляють ніколи — файл існує лише для того, щоб людина оком глянула, чи не ховається там щось справжнє.

Файл перезаписується цілком наприкінці кожного запуску, тож він завжди показує поточний стан: дублів не буває, а пропозиція зникає сама, щойно домен потрапляє в блокування. Якщо пропонувати нема чого — файл видаляється. Якщо ж жодне PDF-джерело не відпрацювало (мережа, сервер недоступний), файл не чіпається взагалі: порожній результат тоді означає «нема чого сказати», а не «пропозицій більше немає».

Уламки відсіюються автоматично. Дорадчий прохід склеює рядки пробілом, тож коли PDF-редактор переніс рядок посеред імені, лишається початок, який випадково валідний сам по собі: `kinozapasho20.kinoza.top` → `…kinoza.to` (Тонга), `wwwlordfilm52.kinozi.link` → `…kinozi.li` (Ліхтенштейн). Ознака надійна — серед відомих доменів є довший, для якого кандидат є початком, причому обрив припадає **всередину** лейбла. Такі кандидати прибираються з поясненням у лозі:

```
INFO ... Skipping possibly missed domain kinozapasho20.kinoza.to: looks like a truncated form of already known kinozapasho20.kinoza.top
```

Якщо ж одразу за кандидатом стоїть крапка, це не обрив, а звичайна ієрархія (`ivi.ru` для `ivi.ru.example`) — такий кандидат лишається. Теоретично можливий і хибний відсів: `example.co` — самостійний домен, який виглядає як обрізаний `example.com`. Ціна помилки низька — у гіршому разі людині не запропонують подивитися на ім'я, у блокування воно однаково не потрапляє, — і кожен відсів видно в лозі.

На «Переліку» від 20.08.2026, звіреному з реальним переліком блокування (54 608 доменів), дорадчий прохід дав 11 кандидатів, після відсіву лишився **один** — `new.com`. Решта розійшлася так: п'ять збіглися з уже відомими доменами; три (`ivi.ru`, `ivi.az`, `ott-antifriz.com`) перестали бути «знахідками», щойно службовий префікс почав зрізатися й після евристичного лікування — тепер вони потрапляють у результат безпосередньо; два прибрав автоматичний відсів уламків.

**Як сказати «оце більше не пропонуй»?**  
Створіть поруч файл `possible_missed_domains.ignore` — по одному домену на рядок, рядки з `#` на початку та порожні ігноруються:

```
# уламок від перенесення рядка всередині hdplayer.kinogo-new.com
new.com
```

Домен звідси більше не потрапить у пропозиції, навіть якщо дорадчий прохід «знайде» його знову. Видаляти `possible_missed_domains.txt` вручну не треба — наступний запуск перезапише його вже без заглушених записів.

**Чому PDF із сервісів агресора не завантажується?**  
Переконайтеся, що `urlAggressorServices` і `AggressorServices_SOURCE_DOMAIN` у `cip.gov.ua.properties` коректні. Логи вкажуть на проблему (наприклад, 404).

**Як зрозуміти, чи перелік сервісів агресора актуальний, а не застарілий кеш?**  
Дивіться в лог одне з трьох повідомлень: `Downloaded fresh PDF` (щойно оновлено), `Cached PDF is still fresh … skipping download` (кеш ще не застарів, усе гаразд) або `Failed to refresh stale cached PDF, falling back to on-disk copy` (сервер недоступний, використано застарілу копію — варто перевірити мережу чи сам сайт nrada.gov.ua). Термін придатності задається `AggressorServices_max_age_hours` (типово 24 години).

**Чому домен із розпорядження не потрапив у результат?**  
Найімовірніші причини видно в лозі. `Refusing to block a public suffix` — ім'я звелося до публічного суфікса (`com.ua`, `co.uk`), блокувати який означало б покласти цілу зону. `Invalid TLD` — домен верхнього рівня не пройшов перевірку. `Skipping IP address` — це IP, а не домен. У дебаг-режимі (`-d`) видно й проміжні кроки очищення.

**Що означає `SSL verification failed … not listed in ssl_bypass_hosts`?**  
Джерело віддало некоректний сертифікат, а його хоста немає в `ssl_bypass_hosts`, тож утиліта відмовилася вимикати перевірку — це навмисно. Якщо хост справді ваш і сертифікат справді зламаний, додайте його до `ssl_bypass_hosts`. Якщо ні — це привід перевірити, чи не підміняє хтось трафік.

**Як вимкнути логування у файл?**  
Відредагуйте `logback.xml`, прибравши `<appender-ref ref="FILE" />` із потрібних логерів.

### Внесок у проєкт

Хочете зробити утиліту ще крутішою? 😎 Ми відкриті до ідей, патчів і пропозицій! Ось як можна долучитися:

- **Повідомте про баг**: Створіть [issue](https://github.com/oldengremlin/cip_gov_ua_getter/issues) з описом проблеми.
- **Запропонуйте фічу**: Поділіться ідеєю в issues — від паралельної обробки до підтримки нових форматів.
- **Надішліть Pull Request**: Форкніть репо, зробіть зміни і надішліть PR. Не забудьте описати, що ви додали!
- **Переклад документації**: Допоможіть перекласти `README.md` чи `LICENSE-UKR.md` іншими мовами.

Перед внеском ознайомтеся з [Apache License 2.0](LICENSE). Давайте будувати велосипеди разом! 🚴

## Ліцензія

Apache License 2.0. Див. [LICENSE](LICENSE) та [NOTICE](NOTICE).  
Пояснення українською: [LICENSE-UKR.md](LICENSE-UKR.md).

## Пов'язані проєкти

- [AS12593-BLOCK](https://github.com/oldengremlin/AS12593-BLOCK.git) —
  практичні результати роботи двох проєктів, `cip_gov_ua_getter` і
  ASBlockWar.
- [ASBlockWar](https://github.com/oldengremlin/asblockwar.git) — суміжний
  проєкт, над яким ведеться паралельна робота.

## Історія змін

Повний перелік змін за версіями — у [CHANGELOG.md](CHANGELOG.md).

## Контакти

Питання, баги, ідеї? Відкривайте [issues](https://github.com/oldengremlin/cip_gov_ua_getter/issues) в репозиторії.

