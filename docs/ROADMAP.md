# Дорожная карта

- Подтвердить поиск и сохранение на физических контроллерах с актуальной и старой прошивкой.
- Когда будет доступна DEVICE-DISCOVERY-001, сверить ограничения discovery.json и проверить новый API на плате в AP и обычной Wi-Fi-сети, включая смену IP.
- Перед повышением targetSdk до 37 добавить обработку запроса, отказа и отзыва `ACCESS_LOCAL_NETWORK` для прямого LAN-доступа. Проверить поиск и управление через WebView. [Android Developers](https://developer.android.com/privacy-and-security/local-network-permission)
