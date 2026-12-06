[English](README.md) | [Polski](README.pl.md)

# Auggie Monthly Cost (Local)

Lekka wtyczka do IDE z rodziny JetBrains, która wyświetla na **dolnym pasku stanu (Status Bar)** bieżące koszty korzystania z **Auggie / Augment CLI** w aktualnym miesiącu kalendarzowym — **w 100% lokalnie i offline**, bez tokenów API i bez zapytań sieciowych.

---

## Główne funkcje

* **Widget na dolnym pasku stanu (`Auggie: $12.34`):** pokazuje wydatki w USD z bieżącego miesiąca kalendarzowego dla wszystkich lokalnych projektów (lub opcjonalnie tylko dla otwartego projektu), z uwzględnieniem estymacji System & Context Engine, jeśli jest włączona.
* **100% lokalnie i offline (bez tokena API):** czyta lokalne logi sesji bezpośrednio z dysku (`~/.augment/sessions-v2`), bez podawania tokena Augment i bez wysyłania jakichkolwiek danych poza komputer.
* **Estymacja kosztów System & Context Engine:** lokalne pliki logów nie zawierają kosztów System & Context Engine, dlatego wtyczka może doliczać konfigurowalny narzut procentowy (domyślnie włączony na `10%`, z obsługą wartości ułamkowych np. `12.6%`) do kwoty na pasku stanu, sumy dziennej (`Today`) i śledzenia budżetu, pokazując w tooltipie i popupie osobno **Usage (logs)** oraz pozycję **System & Context Engine (`<X>%`)** z wyliczoną kwotą.
* **Budżet miesięczny ustawiany przez użytkownika:** możliwość ustawienia własnego limitu miesięcznego w USD oraz progu ostrzeżenia (domyślnie `80%`), co zmienia kolor kwoty na pasku stanu (domyślny → pomarańczowy ostrzegawczy → czerwony po przekroczeniu) oraz może wyświetlać jednorazowe w miesiącu powiadomienie w IDE.
* **Rozbudowany tooltip i popup po kliknięciu:**
  * Najechanie myszą pokazuje koszt miesiąca, wykorzystanie budżetu, koszt dzisiejszy, liczbę zapytań, aktywny zakres oraz czas ostatniego odświeżenia.
  * Kliknięcie otwiera okienko popup z podsumowaniem miesiąca i dnia, licznikiem tokenów/kredytów, paskiem postępu budżetu, rozbiciem **Top Projects** oraz **Top Models**, a także akcjami **Refresh Now**, **Settings...** i **Open Sessions Folder**.
* **Brak zewnętrznych zależności JSON:** wykorzystuje wbudowanego w platformę IntelliJ parsera `com.google.gson.JsonParser` wraz ze strumieniowym czytnikiem obiektów JSON (`JsonObjectStreamReader`), obsługując zarówno `.jsonl`, jak i wieloliniowe pliki JSON, niedokończone linie podczas zapisu na żywo oraz bezpieczne pomijanie plików niebędących JSON-em.
* **Wysoka wydajność bez zawieszania IDE:** całe skanowanie i parsowanie działa poza wątkiem UI (`Dispatchers.IO`), bez indeksowania IntelliJ VFS, z pomijaniem starych plików po `mtime`, hybrydą `WatchService` + timera oraz przyrostowym doczytywaniem nowych bajtów przez `FileChannel`.

---

## Wymagania i kompatybilność

* **Wspierane IDE:** JetBrains IDE **2025.3+** (`sinceBuild = "253"`), zweryfikowane przez `verifyPlugin` dla `2025.3` oraz `2026.1`–`2026.3` (zależność wyłącznie od `com.intellij.modules.platform`, dzięki czemu wtyczka działa w IntelliJ IDEA, WebStorm, PyCharm, GoLand, Rider, CLion, RustRover itd.).
* **Instalacja gotowej paczki:** nie wymaga JDK, Gradle ani klonowania repozytorium — wystarczy pobrać gotowy plik `.zip` z **GitHub Releases** i zainstalować w IDE.
* **Do zbudowania ze źródeł:** **JDK 21** (Gradle Wrapper `./gradlew` / `gradlew.bat` znajduje się w repozytorium — osobna instalacja Gradle nie jest potrzebna).

---

## Pobranie gotowego `.zip` z GitHuba (zalecane)

Aby nie budować wtyczki na kolejnym komputerze, pobierz gotową paczkę zbudowaną automatycznie przez GitHub Actions:

1. **Z zakładki GitHub Releases (wersje stabilne):**
   Wejdź na stronę [**Releases**](https://github.com/czeczekmichal/auggie-cost-plugin/releases) w tym repozytorium i pobierz plik `auggie-cost-plugin-<wersja>.zip` z najnowszego wydania.
2. **Z zakładki GitHub Actions (najnowsze buildy z `main` / PR):**
   Wejdź w zakładkę [**Actions**](https://github.com/czeczekmichal/auggie-cost-plugin/actions) → wybierz ostatni zielony run **CI** → pobierz artefakt **`auggie-cost-plugin-zip`**.

### Publikacja nowego wydania (dla utrzymujących repozytorium)

* **Przez tag Git:**
  ```bash
  git tag v0.1.0
  git push origin v0.1.0
  ```
* **Lub ręcznie z UI GitHuba:** wejdź w **Actions → Release Plugin → Run workflow**, opcjonalnie wpisz wersję (albo zostaw puste, aby użyć `pluginVersion` z `gradle.properties`) oraz opcjonalnie zaznacz checkbox **`Run IntelliJ Plugin Verifier`**, jeśli chcesz dodatkowo zweryfikować kompatybilność z wieloma wersjami IDE, i kliknij **Run workflow**.

Workflow automatycznie uruchamia `./gradlew test buildPlugin` (oraz `./gradlew verifyPlugin`, gdy checkbox jest zaznaczony) i podpina gotowy plik `.zip` do nowego wydania w **GitHub Releases**.

---

## Jak zbudować plik `.zip` wtyczki ze źródeł

1. **Sklonuj repozytorium:**
   ```bash
   git clone https://github.com/czeczekmichal/auggie-cost-plugin.git
   cd auggie-cost-plugin
   ```

2. **Upewnij się, że aktywne jest JDK 21** (jeśli domyślna `java` ma inną wersję, wskaż JDK 21 przez `JAVA_HOME`):
   * **macOS / Linux:**
     ```bash
     export JAVA_HOME=/sciezka/do/jdk-21
     ./gradlew buildPlugin
     ```
   * **Windows (PowerShell):**
     ```powershell
     $env:JAVA_HOME = "C:\Sciezka\Do\jdk-21"
     .\gradlew.bat buildPlugin
     ```
   * **Windows (Wiersz polecenia / CMD):**
     ```cmd
     set JAVA_HOME=C:\Sciezka\Do\jdk-21
     gradlew.bat buildPlugin
     ```

3. **Gotowy plik instalacyjny `.zip`:**
   Po zakończeniu budowania paczka znajduje się w katalogu:
   ```text
   build/distributions/auggie-cost-plugin-0.1.0.zip
   ```

### Przydatne komendy deweloperskie

* **Uruchomienie testów jednostkowych i platformowych:**
  ```bash
  ./gradlew test
  ```
* **Weryfikacja zgodności API przez JetBrains Plugin Verifier:**
  ```bash
  ./gradlew verifyPlugin
  ```
* **Uruchomienie testowej instancji IntelliJ (sandbox) z zainstalowaną wtyczką:**
  ```bash
  ./gradlew runIde
  ```

---

## Instalacja w IntelliJ IDEA (i innych IDE JetBrains)

1. Pobierz plik `auggie-cost-plugin-<wersja>.zip` z [**GitHub Releases**](https://github.com/czeczekmichal/auggie-cost-plugin/releases) (lub zbuduj lokalnie `build/distributions/auggie-cost-plugin-0.1.0.zip`).
2. Otwórz IDE JetBrains (`2025.3+`).
3. Wejdź w **Settings / Preferences** (`Ctrl+Alt+S` na Windows/Linux, `Cmd+,` na macOS) → **Plugins**.
4. Kliknij ikonę **⚙️ (koło zębate)** w prawym górnym rogu zakładki Plugins i wybierz **Install Plugin from Disk...**.
5. Wskaż pobrany plik `auggie-cost-plugin-*.zip` i zatwierdź.
6. Zrestartuj IDE, jeśli pojawi się taka prośba (wtyczka wspiera także dynamiczne ładowanie).
7. Na **dolnym pasku stanu** po prawej stronie pojawi się **`Auggie: $...`** (lub `Auggie: --`, jeśli lokalny katalog `sessions-v2` jeszcze nie istnieje).

---

## Konfiguracja i prywatność

Ustawienia znajdziesz w **Settings / Preferences → Tools → Auggie Monthly Cost (Local)**:

* **Data Source (Local Only):**
  * **Sessions directory:** zostaw puste, aby wtyczka automatycznie wykryła katalog sesji (`~/.augment/sessions-v2` / `%USERPROFILE%\.augment\sessions-v2`, z fallbackiem np. na `~/augment/sessions-v2`), albo wskaż własny folder.
  * **Test Scan:** wykonuje natychmiastowy testowy skan wybranego/wykrytego folderu i wyświetla liczbę plików oraz sumę za bieżący miesiąc.
* **System & Context Engine (Estimated):**
  * **Include estimated System & Context Engine cost:** opcja domyślnie włączona. Dolicza szacowany narzut procentowy do kosztów odczytanych z logów `sessions-v2`, aby uwzględnić koszty System & Context Engine nieobecne w lokalnych logach. Wyliczony narzut wchodzi do sumy na pasku stanu, kosztu dzisiejszego (`Today`), postępu/alertów budżetu oraz wyniku **Test Scan**.
  * **Overhead percentage (%):** wartość procentowa z zakresu `0–1000` (domyślnie `10`; obsługuje również ułamki, np. `12.6`). Gdy opcja jest aktywna, tooltip i popup wyświetlają osobno **Usage (logs)** oraz pozycję **System & Context Engine (`<X>%`)** z założonym procentem w nawiasie i wyliczoną kwotą USD, natomiast tabele **Top Projects** i **Top Models** pokazują surowe kwoty bezpośrednio z logów.
* **Monthly Budget:**
  * **Monthly budget (USD):** opcjonalny limit miesięczny w USD (puste pole lub `0` wyłącza śledzenie budżetu).
  * **Warning threshold (%):** próg procentowy (`1–100`, domyślnie `80`), po którym tekst na pasku zmienia kolor na ostrzegawczy.
  * **Show notification once per month when budget threshold is reached:** włącza/wyłącza jednorazowe w miesiącu powiadomienie w IDE po osiągnięciu progu ostrzegawczego lub `100%` budżetu.
* **Display & Behavior:**
  * **Refresh interval (seconds):** zapasowy interwał odświeżania (`5–3600`, domyślnie `15`; zmiany na dysku są też wykrywane na bieżąco przez `WatchService`).
  * **Decimal places:** dokładność wyświetlania kwot — `$0.00` (`2`) lub `$0.0000` (`4`).
  * **Use UTC timezone instead of local system timezone:** wybór strefy czasowej (lokalna systemowa vs UTC) dla granicy dnia i miesiąca kalendarzowego.
  * **Show cost for current project only:** ogranicza widok paska stanu i popupu tylko do bieżącego projektu (`cwd`) zamiast sumy ze wszystkich projektów na tym komputerze.

### Zakres danych i ślad na dysku

* **Tylko bieżący komputer:** wtyczka uwzględnia wyłącznie lokalne logi sesji z tej maszyny (nie pobiera danych z innych komputerów, agentów chmurowych ani CI).
* **Dokładne obliczenia i deduplikacja:** kwoty są liczone przez `BigDecimal` na podstawie `billingMetadata.cost_usd` (z fallbackiem na `usage.cost.total`), z opcjonalnym narzutem System & Context Engine liczonym również w `BigDecimal`, i globalnie deduplikowane po `transaction_id` / `requestId`.
* **Brak zbędnych plików na dysku:** cache zliczeń bieżącego miesiąca istnieje **wyłącznie w pamięci RAM**; jedynym plikiem zapisywanym przez wtyczkę jest standardowa konfiguracja JetBrains (`auggieCost.xml` w katalogu opcji IDE).

---

## Struktura projektu

```text
src/main/kotlin/com/github/mc/auggiecost/
├── data/       # Strumieniowy czytnik JSON, parser Gson, wyszukiwanie ścieżek, agregator BigDecimal
├── service/    # Serwis aplikacyjny, przyrostowy cache FileChannel, WatchService, alerty budżetowe
├── settings/   # PersistentStateComponent (auggieCost.xml) oraz panel ustawień Kotlin UI DSL v2
└── ui/         # StatusBarWidgetFactory, CustomStatusBarWidget, formatowanie oraz okno popup JBPopup
```
