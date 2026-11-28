# Compose State Analyzer

CLI-анализатор исходников Jetpack Compose и Compose Multiplatform на Kotlin PSI. Он показывает, из каких входных параметров складывается состояние и при каких условиях выполняются ветви внутри `@Composable`.

## Сборка и запуск

Нужен JDK 17 или новее. Gradle Wrapper загружает Gradle, Maven Central предоставляет зависимости. Android SDK и сборка анализируемого приложения для анализа исходников не требуются.

```bash
./gradlew test installDist
build/install/compose-state-analyzer/bin/compose-state-analyzer analyze /path/to/project
```

Для проекта с несколькими модулями передайте общий корень `composeApp` и `shared`. Следующая команда сохранит отчёт для двух выбранных компонентов.

```bash
build/install/compose-state-analyzer/bin/compose-state-analyzer analyze \
  /path/to/kmp-sample-26-main \
  --entry WordsCardsContent --entry WordsListContent \
  --output report.json
```

Поддерживается путь к отдельному файлу `.kt`. `--entry` принимает короткое или полное имя функции и может повторяться. Короткое имя выбирает все совпадения. Если некоторые запрошенные имена отсутствуют, CLI сообщает об этом и завершает работу с кодом 2. По умолчанию JSON выводится в stdout.

## Содержимое отчёта

| Поле | Содержимое |
| --- | --- |
| `composables` | Функции с аннотацией Compose, относительные пути и позиции, параметры, типы, значения по умолчанию и признак Preview. Учитываются импорт с псевдонимом, импорт через `*`, полное имя и исходные `typealias`. |
| `models` | Доступные в исходниках классы параметров и явно типизированных локальных переменных. Для `data class` приводятся поля, для `sealed class` и `sealed interface` — прямые варианты, для `enum` — константы. Также сохраняются объявления вычисляемых свойств. |
| `bindings` | Инициализаторы и делегаты локальных переменных. Например, для проверки `currentWord == null` видно объявление `val currentWord = state.currentWord`. |
| `decisions` | `if`, `when`, безопасные вызовы `?.` и оператор `?:`. У каждой ветви есть собственное `condition` и полное условие пути `path`, учитывающее окружение и приоритет ветвей. |
| `renderCalls` | Найденные вызовы компонентов с условиями отображения и идентификаторами окружающих ветвей. Условие внутри аргумента, например в `Text(if (...) ...)`, получает ссылку `renderArgumentOf`. |
| `diagnostics` | Ошибки синтаксического разбора с указанием файла и позиции. |

Внутри условий распознаются `&&`, `||`, `!`, сравнения, `is` и `in`, проверки на `null`, `isEmpty`, `isNotEmpty`, `isBlank`, `isNotBlank`, `isNullOrEmpty` и `isNullOrBlank`. Проверка вроде `items.size >= 2` хранится как сравнение операндов. Для `when` учитываются проверки по объекту, несколько меток в одной ветви и дополнительное условие после `if`.

### Пример

```kotlin
@Composable
fun Results(loading: Boolean, items: List<String>) {
    when {
        loading -> LoadingIndicator()
        items.isEmpty() -> EmptyResults()
        else -> ResultsList(items)
    }
}
```

У ветки `EmptyResults` собственное условие — `items.isEmpty()`, а условие пути — `!loading && items.isEmpty()`. Если в теле функции встречается `if (loading) return`, путь следующих операторов включает `!loading`.
