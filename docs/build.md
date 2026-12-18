# Сборка из исходников

Все команды ниже выполняются из корня проекта в PowerShell 7, кроме блоков Bash. Инструменты требуются только разработчику. Первое получение зависимостей требует интернета или подготовленного кеша.

## Windows x64

Нужны Windows 10 (1809 или новее) либо Windows 11 x64 и .NET SDK 10 с поддержкой WPF. Сборка проверена на SDK 10.0.405. Для Bluetooth используется WinRT. Ссылки Windows SDK загружаются при восстановлении проекта.

```powershell
dotnet run --project tests/DesktopChecks -c Release
.\windows\build.ps1
```

При нескольких SDK используйте параметр `-Dotnet` с полным путём к нужному `dotnet.exe`. Скрипт выполняет self-contained publish для `win-x64` с упаковкой управляемых и нативных зависимостей в один файл. Для NSIS загружает пакет `NSIS-Package 3.13.0.1` в `.tools`, проверяет SHA-256 и собирает установщик. Оба результата в `dist`. Параметр `-OutputDirectory` позволяет собрать обновление в отдельную папку, пока предыдущая копия открыта.

`ClipBridge.exe --tray` запускает приложение в трее. Команда `ClipBridge.exe --self-check` проверяет запуск с временным профилем и сокетом на loopback, затем завершает работу с кодом 0 при успехе. Проверка использует отдельный временный порт и не обращается к работающей копии.

Установщик работает под текущим пользователем и по умолчанию выбирает `%LOCALAPPDATA%\Programs\ClipBridge`. Перед обновлением или удалением завершите приложение через меню в трее. При переносе отдельного EXE обновите автозапуск в настройках.

## Android

Нужны JDK 17 или 21, Android SDK с Platform 35, Build Tools 35.0.0 и 34.0.0. Укажите `JAVA_HOME` и `ANDROID_HOME`. Репозиторий содержит Gradle Wrapper 8.10.2. Используются AGP 8.8.2 и Kotlin 2.0.21.

```powershell
.\android\gradlew.bat -p android testDebugUnitTest assembleDebug
.\android\build-local.ps1
```

Первая команда собирает тестовый APK в `android/app/build/outputs/apk/debug/app-debug.apk`. Вторая выпускает подписанный `dist/ClipBridge.apk`. При первой локальной сборке создаётся собственный RSA-ключ в `%LOCALAPPDATA%\ClipBridgeSigning\ClipBridge.p12`, пароль защищается DPAPI в `password.dpapi` под той же учётной записью. Это отдельный ключ подписи пакета. Он не включён в исходники. Для обновления уже установленного APK сохраните исходную подпись и увеличьте `versionCode`. Потеря ключа потребует переустановки приложения с потерей его локальных настроек. Не публикуйте ключ или пароль.

При готовом кеше можно использовать `-Gradle C:\путь\к\gradle.bat -Offline`. Для Robolectric разрешён локальный каталог с библиотеками через `ROBOLECTRIC_SDK_DIR`.

На Linux и macOS для отладочной сборки выполните

```bash
cd android
bash gradlew testDebugUnitTest assembleDebug
```

Для самостоятельной release-сборки передайте процессу Gradle `CLIPBRIDGE_KEYSTORE` с абсолютным путём к хранилищу, `CLIPBRIDGE_STORE_PASSWORD`, `CLIPBRIDGE_KEY_ALIAS`, `CLIPBRIDGE_KEY_PASSWORD` и запустите `assembleRelease`. Без параметров подписи Gradle формирует неподписанный release.

## Все сетевые тесты

Тест совместимости слушает только `127.0.0.1` на временном порту. Проверка обнаружения отправляет mDNS-запрос в активную локальную сеть. Запускать её следует в сети, где разрешён multicast.

```powershell
.\android\gradlew.bat --version
$lib = (Resolve-Path "$HOME\.gradle\wrapper\dists\gradle-8.10.2-bin\*\gradle-8.10.2\lib" | Select-Object -First 1).Path
.\tests\Interop\run.ps1 -Lib $lib -Large
.\tests\AndroidSession\run.ps1 -Lib $lib -Large
dotnet run --project tests/Discovery
dotnet run --project tests/Discovery -- --bluetooth
```

Параметр `-Large` включает передачу больше 1 ГиБ. Используйте локальный диск с запасом в несколько ГиБ для временных файлов. Без параметра проверка выполняется на меньших данных. Если задан `GRADLE_USER_HOME`, скорректируйте путь к `lib`. Скрипты используют компилятор Kotlin из дистрибутива Gradle и проверяют SHA-256 пакета `org.json`.

Проверка `--bluetooth` требует включённого Bluetooth-адаптера на Windows. На время теста выключите приём по Bluetooth в ClipBridge на ПК. Тест дважды регистрирует и снимает службу без обмена данными. В CI выполняется проверка тех же адаптеров потоков на loopback.

Опционально проверьте QR с помощью ZXing после сборки Android на компьютере с локальным IPv4. Файлы отрисовки содержат имя компьютера и сетевой адрес, не добавляйте их в репозиторий.

```powershell
dotnet run --project tests/DesktopChecks -c Release -- .tools/checks
$zxing = (Get-ChildItem "$HOME\.gradle\caches\modules-2\files-2.1\com.google.zxing\core\3.5.3" -Recurse -Filter *.jar | Select-Object -First 1).FullName
java -cp $zxing tests/DesktopChecks/DecodeQr.java .tools/checks/DevicesNav.png
```

`tests/Installer.ps1` проверяет реальную установку в отдельный каталог, контрольную сумму, запуск и удаление. Требуется чистый профиль без установленной копии и ярлыка ClipBridge. Скрипт временно создаёт ярлык и запись в списке установленных программ.

## GitHub Actions

Файл [build.yml](../.github/workflows/build.yml) описывает сборку Windows и Android при push, pull request и ручном запуске. В Windows выполняются проверки WPF, двух сетевых модулей и упакованного EXE. Android выполняет тесты, собирает и проверяет подпись APK. Артефакты называются `ClipBridge-Windows-x64` и `ClipBridge-Android`.

По умолчанию создаётся устанавливаемый APK с тестовой подписью. Для выпуска из основной ветки настройте секреты `CLIPBRIDGE_KEYSTORE_B64` с содержимым хранилища в Base64, `CLIPBRIDGE_STORE_PASSWORD`, `CLIPBRIDGE_KEY_ALIAS` и `CLIPBRIDGE_KEY_PASSWORD`. В pull request ключ выпуска не передаётся. Локальная и CI-сборка смогут обновлять друг друга только при одинаковой подписи.
