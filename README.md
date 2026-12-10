# AgroPOS Android HSPA Bridge App

Turn any Android smartphone with an active SIM card into a dedicated HSPA SMS & Voice Call Modem for Ch Agro Services POS.

## POS-Only Silent Mode (Hide Alerts & Calls on Phone)
When connected to the POS with **POS-Only Silent Mode** enabled, incoming SMS messages and incoming calls are routed straight to the POS while staying quiet on the Android device:
1. **Silent SMS Role (`Default SMS App`)**: Tap **Silent SMS Role** in the app so stock messaging apps do not receive SMS broadcasts or show SMS notifications on the phone.
2. **Silent Calls Role (`Call Screening`)**: Tap **Silent Calls Role** so Android silences the phone ringer, disables call vibration, and skips incoming call notifications on Android 10+.
3. **Hide Call Screen (`InCallService / Default Dialer`)**: Tap **Hide Call Screen** so Android hides the stock incoming call popup completely and lets POS Answer, Decline, or Send DTMF tones directly.
4. **Notification Shield**: Optional Notification Access listener that automatically dismisses any stock SMS/Call notifications while the POS bridge is active.
5. Normal phone ringer/alerts automatically restore whenever you tap **Stop** or disconnect from POS.

## Supported Connections
1. **Wi-Fi / Internet (POS Server Relay)**: Enter POS Server URL + 6-digit Pairing Code in the app.
2. **Direct LAN IP**: Connect POS directly to `ws://<phone-ip>:8765` on your local Wi-Fi network.
3. **USB Cable**:
   - **ADB Forward**: Run `adb forward tcp:8765 tcp:8765` on PC and connect to `ws://127.0.0.1:8765`.
   - **USB Tethering**: Enable USB Tethering on Android and connect via the USB IP (e.g. `192.168.42.129:8765`).
4. **Bluetooth**:
   - **Classic Bluetooth SPP (AT Modem)**: Pair Android to PC via Bluetooth and open the outgoing Bluetooth Serial COM port from POS.
   - **Web Bluetooth BLE GATT**: Click "Pair via Bluetooth (BLE)" directly in Chrome/Edge POS.

## How to Build the `.apk`
1. Open the `android-hspa-bridge` folder in **Android Studio** (or extract the downloaded `.zip`), and click **Build -> Build Bundle(s) / APK(s) -> Build APK(s)** (or run `gradle assembleDebug` with JDK 17 + Android SDK 34).
2. Upload the generated `.apk` inside **POS -> Messaging -> WhatsApp API & HSPA Modem Setup -> Android Phone HSPA Modem** so every POS terminal and phone can download & install it directly from the system.
