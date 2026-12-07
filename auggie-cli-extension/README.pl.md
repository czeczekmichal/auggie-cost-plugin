[English](README.md) | [Polski](README.pl.md)

# Auggie Monthly Cost — Rozszerzenie CLI (PowerShell / Terminal)

Lekkie, bezależnościowe rozszerzenie do **Auggie CLI (`1.2.0+`)**, które wyświetla bieżące koszty lokalnego użycia w aktualnym miesiącu kalendarzowym **bezpośrednio na dolnym pasku terminala** w TUI Auggie oraz dodaje komendę `/monthly-cost` z takim samym rozbiciem jak wtyczka do IntelliJ — **w 100% lokalnie i offline**, z własną, niezależną konfiguracją.

---

## Podgląd

### Dolny pasek statusu w terminalu

![Dolny pasek statusu w Auggie CLI z rozbiciem na koszt miesięczny i dzisiejszy](../docs/images/auggieCLI.png)

### Interaktywny raport `/monthly-cost`

![Okno szczegółowego raportu /monthly-cost w Auggie CLI](../docs/images/auggieCLI-moreDetails.png)

---

## Funkcje

* **Dolny pasek statusu w terminalu:** automatycznie wyświetla w stopce TUI Auggie np. `Auggie Month: $50.20 (model $45.64 / sys $4.56) • Today: $5.50 (model $5.00 / sys $0.50)` (lub `Auggie Month: $50.20/$60.00 (83.7%, model $45.64 / sys $4.56) • Today: $5.50 (model $5.00 / sys $0.50)` po ustawieniu budżetu). Nawias `(model ... / sys ...)` znika automatycznie, gdy `includeSystemAndContextEngineCost` ma wartość `false`. Po ustawieniu budżetu tekst świeci na żółto od `>= 80%` i na czerwono od `>= 90%`.
* **Interaktywny raport `/monthly-cost`:** otwiera okienko w terminalu z identycznym zakresem danych jak popup w IntelliJ:
  * **This month** (suma miesięczna, liczba zapytań, tokeny, kredyty)
  * **Usage (logs)** oraz osobna pozycja **System & Context Engine (`<X>%`)** (domyślnie włączona na `10%`, z obsługą ułamków np. `12.6%`)
  * **Today** (koszt dzisiejszy i liczba zapytań)
  * **Monthly Budget** (pasek postępu budżetu, jeśli ustawiony)
  * **Top Projects** i **Top Models** (surowe zużycie z logów)
  * Skróty klawiszowe w oknie: `[r]` Odśwież, `[p]` Przełącz zakres (*Wszystkie projekty* ↔ *Bieżący projekt*), `[Esc/Enter/q]` Zamknij.
* **Aktualizacja na żywo:** odświeża koszt przy starcie (`session_start`), po każdej odpowiedzi asystenta (`turn_end` / `agent_end`), przy przełączaniu sesji oraz co ustawiony interwał w tle — z przyrostowym doczytywaniem plików (`fs.readSync`) bez ponownego parsowania starych danych.
* **Dokładne obliczenia bez zależności zewnętrznych:** korzysta z `BigInt` (brak błędów zaokrągleń zmiennoprzecinkowych) i wyłącznie wbudowanych modułów Node.js — bez `npm install`.
* **Osobna konfiguracja:** własny plik `~/.augment/monthly-cost.json` (`%USERPROFILE%\.augment\monthly-cost.json`), całkowicie niezależny od ustawień wtyczki IntelliJ.

---

## Wymagania

* **Auggie CLI `1.2.0+`** (z katalogiem `~/.augment/sessions-v2` i obsługą rozszerzeń; starsza linia `0.x` nie jest wspierana)
* **Node.js** (jest już zainstalowany razem z Auggie CLI)
* Działa w **Windows PowerShell**, **Windows Terminal**, **macOS** i **Linux** (w tym przez SSH oraz wbudowany terminal w IntelliJ/VS Code).

---

## Instalacja

1. **Utwórz katalog `extensions`** wewnątrz swojego katalogu `.augment` (`%USERPROFILE%\.augment\extensions` na Windows, lub `~/.augment/extensions` na macOS/Linux).
2. **Dodaj plik [`monthly-cost.js`](monthly-cost.js)** do tego katalogu (`%USERPROFILE%\.augment\extensions\monthly-cost.js` / `~/.augment/extensions/monthly-cost.js`) — możesz umieścić tam pobrany plik ręcznie albo skopiować go ze sklonowanego repozytorium poniższymi komendami:

* **Windows (PowerShell):**
  ```powershell
  New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\.augment\extensions" | Out-Null
  Copy-Item .\auggie-cli-extension\monthly-cost.js "$env:USERPROFILE\.augment\extensions\monthly-cost.js"
  ```
* **macOS / Linux:**
  ```bash
  mkdir -p ~/.augment/extensions
  cp ./auggie-cli-extension/monthly-cost.js ~/.augment/extensions/monthly-cost.js
  ```

### Weryfikacja w PowerShellu / terminalu

3. Uruchom Auggie w **PowerShellu** (lub innym terminalu) zwykłą komendą:
   ```powershell
   auggie
   ```
4. **Zweryfikuj, czy pojawiły się informacje o kosztach:** spójrz na **dolny pasek statusu** w TUI Auggie (powinna być widoczna linia np. `Auggie Month: $... (Today: $...)`), a dodatkowo możesz wpisać w sesji `/monthly-cost`, aby sprawdzić, czy otwiera się okno z pełnym rozbiciem kosztów.

*(Uwaga: domyślnie rozszerzenie dolicza szacunkowy koszt **System & Context Engine w wysokości 10%**. Aby zmienić tę wartość, użyj w Auggie komendy `/monthly-cost config` i edytuj pole `"systemAndContextEnginePercent"` w utworzonym pliku `monthly-cost.json` — szczegóły w sekcji [Konfiguracja](#konfiguracja-monthly-costjson) poniżej. W trybie nieinteraktywnym `--print` Auggie nie rysuje stopki TUI — tam działa wbudowana flaga `--show-cost`.)*

---

## Aktualizacja z GitHuba (jedna komenda)

Aby zaktualizować (lub zainstalować bez klonowania repozytorium) plik `monthly-cost.js` bezpośrednio z GitHuba do katalogu `~/.augment/extensions` (`%USERPROFILE%\.augment\extensions`), wykonaj:

* **Windows (PowerShell):**
  ```powershell
  & { $ErrorActionPreference = "Stop"; $d = "$env:USERPROFILE\.augment\extensions"; New-Item -ItemType Directory -Force -Path $d | Out-Null; Invoke-WebRequest -UseBasicParsing -Uri "https://raw.githubusercontent.com/czeczekmichal/auggie-cost-plugin/main/auggie-cli-extension/monthly-cost.js" -OutFile "$d\monthly-cost.js.tmp"; Move-Item -Force "$d\monthly-cost.js.tmp" "$d\monthly-cost.js" }
  ```
* **macOS / Linux:**
  ```bash
  mkdir -p ~/.augment/extensions && curl -fsSL "https://raw.githubusercontent.com/czeczekmichal/auggie-cost-plugin/main/auggie-cli-extension/monthly-cost.js" -o ~/.augment/extensions/monthly-cost.js.tmp && mv -f ~/.augment/extensions/monthly-cost.js.tmp ~/.augment/extensions/monthly-cost.js
  ```

Twoja konfiguracja w `~/.augment/monthly-cost.json` pozostaje nienaruszona. Jeśli `auggie` jest aktualnie uruchomione, zrestartuj je, aby wczytać nową wersję skryptu.

---

## Komendy

Wewnątrz interaktywnego `auggie`:

* `/monthly-cost` — otwiera pełny raport miesięcznych kosztów w terminalu.
* `/monthly-cost refresh` — wymusza natychmiastowy skan i wyświetla aktualną sumę.
* `/monthly-cost config` — tworzy plik `~/.augment/monthly-cost.json` z domyślnymi opcjami (jeśli jeszcze nie istnieje) i pokazuje jego ścieżkę.
* `/monthly-cost help` — wyświetla skróconą pomoc.

---

## Konfiguracja (`monthly-cost.json`)

Rozszerzenie działa od razu bez pliku konfiguracyjnego — z domyślnym narzutem **10% dla System & Context Engine** (tak samo jak we wtyczce IntelliJ).

Aby zmienić procent narzutu **System & Context Engine** lub inne ustawienia:
1. Uruchom w interaktywnym `auggie` komendę `/monthly-cost config` — utworzy ona plik konfiguracyjny z domyślnymi wartościami (jeśli jeszcze nie istnieje) i pokaże jego dokładną ścieżkę:
   * **Windows:** `%USERPROFILE%\.augment\monthly-cost.json`
   * **macOS / Linux:** `~/.augment/monthly-cost.json` (lub `$AUGMENT_HOME/monthly-cost.json`)
2. Otwórz ten plik i zmień wartość pola `"systemAndContextEnginePercent"` (np. z `"10"` na `"12.6"` albo `"0"`), lub ustaw `"includeSystemAndContextEngineCost": false`, aby całkowicie wyłączyć doliczanie narzutu.
3. Zapisz plik — zmiany zadziałają automatycznie przy kolejnej turze, cyklu odświeżania lub po wpisaniu `/monthly-cost refresh` (bez restartu `auggie`).

```json
{
  "customSessionsPath": "",
  "includeSystemAndContextEngineCost": true,
  "systemAndContextEnginePercent": "10",
  "monthlyBudgetUsd": "",
  "warningThresholdPercent": 80,
  "criticalThresholdPercent": 90,
  "refreshIntervalSeconds": 15,
  "decimalPlaces": 2,
  "useUtcTimezone": false,
  "currentProjectOnly": false
}
```

### Opis pól

| Pole | Domyślnie | Opis |
|---|---|---|
| `customSessionsPath` | `""` | Własna ścieżka do `sessions-v2` (obsługuje `~/`). Puste = automatyczne wykrywanie `~/.augment/sessions-v2`. |
| `includeSystemAndContextEngineCost` | `true` | Czy doliczać szacowany narzut System & Context Engine do kosztów z logów sesji (gdy `false`, nawias `(model ... / sys ...)` znika z paska). |
| `systemAndContextEnginePercent` | `"10"` | Procent narzutu (`0–1000`; obsługuje ułamki np. `"12.6"`). |
| `monthlyBudgetUsd` | `""` | Opcjonalny budżet miesięczny w USD (puste lub `"0"` wyłącza śledzenie budżetu). |
| `warningThresholdPercent` | `80` | Próg procentowy (`1–100`), od którego dolny pasek zmienia kolor na żółty (ostrzegawczy). |
| `criticalThresholdPercent` | `90` | Próg procentowy (`1–100`), od którego dolny pasek zmienia kolor na czerwony (krytyczny). |
| `refreshIntervalSeconds` | `15` | Interwał odświeżania w tle w sekundach (`5–3600`); dodatkowo odświeża się po każdej turze odpowiedzi. |
| `decimalPlaces` | `2` | Dokładność wyświetlania USD (`2` dla `$0.00` lub `4` dla `$0.0000`). |
| `useUtcTimezone` | `false` | Użyj strefy UTC zamiast lokalnej strefy systemowej dla granic dnia i miesiąca. |
| `currentProjectOnly` | `false` | Pokazuj koszty wyłącznie dla bieżącego katalogu roboczego (`cwd`) zamiast wszystkich projektów. |

Zmiany zapisane w `monthly-cost.json` działają automatycznie od kolejnej tury, cyklu odświeżania lub `/monthly-cost refresh` — bez restartu `auggie`.

---

## Testy rozszerzenia

```bash
cd auggie-cli-extension
node --test
```
