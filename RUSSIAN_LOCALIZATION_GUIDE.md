# Инструкция по тестированию русской локализации

## Быстрый старт

Этот документ описывает, как собрать и протестировать APK приложения NOOP с русской локализацией.

## Способ 1: Локальная сборка (Рекомендуется)

### Требования:
- JDK 17+
- Android SDK (API 34)
- Gradle 8.5
- Android-устройство или эмулятор с Android 8.0+

### Шаги:

1. **Клонируйте ветку с русской локализацией:**
```bash
git clone https://github.com/7781291/noop.git
cd noop
git checkout feat/russian-localization
```

2. **Перейдите в папку Android:**
```bash
cd android
```

3. **Создайте файл `local.properties` (если его нет):**
```bash
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
```
Или на Windows:
```cmd
echo sdk.dir=%USERPROFILE%\AppData\Local\Android\sdk > local.properties
```

4. **Соберите Debug APK:**
```bash
./gradlew assembleDebug
```

5. **Найдите собранный APK:**
```
app/build/outputs/apk/debug/app-debug.apk
```

6. **Установите на устройство:**
```bash
./gradlew installDebug
```

Или вручную через ADB:
```bash
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Способ 2: Использование Android Studio

1. Откройте папку `android/` в Android Studio
2. Выберите меню: **Build → Build Bundle(s) / APK(s) → Build APK(s)**
3. Подождите завершения сборки
4. APK будет в `android/app/build/outputs/apk/debug/`

## Тестирование русской локализации

После установки приложения:

1. **Измените язык системы на русский:**
   - Откройте **Параметры → Язык и ввод → Языки**
   - Выберите **Русский**

2. **Перезапустите приложение NOOP**

3. **Проверьте переводы:**
   - ✅ Названия экранов (Сегодня, Интеллект, Прямой эфир и т.д.)
   - ✅ Названия метрик (Восстановление, Нагрузка, Сон и т.д.)
   - ✅ Единицы измерения (мс, уд/мин и т.д.)
   - ✅ Текст навигации и кнопок
   - ✅ Сообщения о данных

## Структура файла локализации

Русский перевод находится в:
```
android/app/src/main/res/values-ru/strings.xml
```

Английский оригинал:
```
android/app/src/main/res/values/strings.xml
```

## Что переведено

✅ **Названия экранов:** 20+ экранов  
✅ **Метрики:** Recovery, Strain, Sleep, HRV, RHR, SpO₂ и другие  
✅ **UI элементы:** Кнопки, навигация, метки  
✅ **Сообщения:** Статус, уведомления, ошибки  

## Возможные проблемы

### Проблема: `gradlew: Permission denied`
**Решение:**
```bash
chmod +x gradlew
```

### Проблема: `SDK location not found`
**Решение:** Создайте `local.properties` с правильным путем к SDK

### Проблема: `Java version mismatch`
**Решение:** Убедитесь, что используется JDK 17:
```bash
java -version
```

## Отправка отзыва

Если вы нашли ошибки в переводе или хотите добавить дополнительные строки:

1. Создайте Issue на GitHub
2. Описание проблемы + скриншот
3. Предложенный перевод

## Полезные ссылки

- [Android Localization Guide](https://developer.android.com/guide/topics/resources/localization)
- [NOOP Repository](https://github.com/7781291/noop)
- [Android Studio Setup](https://developer.android.com/studio)

---

**Веточка:** `feat/russian-localization`  
**Статус:** Готово к тестированию ✅
