# Разработка

Текущая конфигурация проекта использует Gradle 9.6.0, AGP 9.5.3, JDK 17, compileSdk 37, minSdk 21 и targetSdk 32.

```powershell
.\gradlew.bat assembleDebug testDebugUnitTest
```

JVM-тесты поднимают локальный HTTP-имитатор на случайном порту. Для Android Emulator можно поднять HTTP-имитатор с ответами из инженерных заметок на loopback хоста, порт 8765. Установите debug APK, откройте список, нажмите добавление, остановите автоматический поиск и проверьте `10.0.2.2:8765`. Выберите результат и проверьте его появление в сохранённых устройствах.

Физическую проверку выполняйте отдельно в сети владельца. Замерьте время до первого результата и завершения, проверьте остановку и повторный поиск. Используйте экран поиска без отправки команд изменения настроек.

На физическом Android установите APK из `assembleDebug` и тестовый APK из `assembleDebugAndroidTest`. С выбранным Wi-Fi контроллера запустите проверку его HTTP-кодов, ручного адреса и подсети. Для проверки только одного адреса опустите аргумент `scanSubnet`.

```powershell
adb shell am instrument -w -e class com.example.mclightingapp.LocalDiscoveryTest -e controllerIp 10.10.0.1 -e scanSubnet true com.example.mclightingapp.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s McLightingScan
```

Для проверки нового протокола и миграции на Android запустите DeviceStoreTest через AndroidJUnitRunner. Тест использует изолированные SharedPreferences и локальный HTTP-имитатор на loopback. Для редактирования или удаления записи в приложении удерживайте строку сохранённого устройства.
Для управления авторизацией удерживайте строку сохранённого контроллера с постоянным ID и выберите Authorization. После явного выхода следующее открытие приложения не запускает вход автоматически. Чтобы войти снова, выберите устройство или нажмите Connect.

ControllerSessionTest поднимает локальный HTTP-имитатор со сценариями истечения сессии, смены пароля, подмены ID, перенаправления, сетевого отказа и выхода. ControllerCredentialsTest запускается на Android API 23+ через AndroidJUnitRunner и проверяет хранение, разделение паролей по ID и удаление. Для ручной проверки на имитаторе откройте сохранённое устройство, войдите с запоминанием и перезапустите приложение после сброса сессии имитатора. Для проверки выхода повторно запустите приложение после Sign out и проверьте, что команда входа не отправляется.

Для аппаратной проверки привязки WebView и JavaScript используйте ControlNetworkTest с аргументом controllerIp. Он обращается только к публичному discovery.json и проверяет восстановление привязки процесса после уничтожения WebView. На смартфоне переключайте мобильные данные вручную. Сравнивайте строки Bound, WebView document loaded и Released в Logcat McLightingRoute.

Для воспроизведения проверки тел POST запустите на хосте `node app/src/androidTest/fixtures/route-simulator.js`. Имитатор доступен только на loopback, на портах 80 и 8765. На эмуляторе запустите метод `ControlNetworkTest#controllerWebViewPreservesPostBodiesOnEmulator` с аргументом `emulatorPostProbe=true`. Тест проверяет синтетические HTTP-тела, включая Blob. Настоящие команды OTA не отправляются.

## Проверка нативного интерфейса

Установите APK приложения и инструментальных тестов на Android Emulator (API 33+). Стенд читает исходные WEB-ресурсы McLightingIDF и моделирует открытую и закрытую IP-сессии. В отдельном терминале укажите путь к каталогу прошивки.

```powershell
node app/src/androidTest/fixtures/ui-simulator.js D:/Projects/temp/McLightingIDF/web_interface
adb -e shell am instrument -w -e class com.example.mclightingapp.App005UiTest -e app005Screenshots true com.example.mclightingapp.test/androidx.test.runner.AndroidJUnitRunner
adb -e pull /sdcard/Android/data/com.example.mclightingapp/files/app005/. build/app005-screenshots
```

Для проверки переноса длинного имени установите в настройках эмулятора увеличенный шрифт. Тест меняет язык приложения между английским и русским и восстанавливает его после выполнения.

## Имена APK

APK основного приложения и экспериментального QuickJS-модуля получают имя `McLightingApp-<versionName>-<YYYY-MM-DD>-<variant>.apk`. Например, `McLightingApp-1.0.0-2026-12-18-debug.apk`. Версия берётся из конфигурации варианта Android (`versionName`), дата — локальная календарная дата запуска Gradle. Для новой версии изменяйте versionName и versionCode в build.gradle. Переименование выполняется через Android Components API и отражается в output-metadata.json.

Сборка подписанного пользовательского APK и ручная публикация описаны в [APP-RELEASE-002](APP-RELEASE-002_REPORT.md).
