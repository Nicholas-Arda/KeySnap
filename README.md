<p align="center">
  <img src="store/play-listing/keysnap_feature_graphic.png" alt="KeySnap: Give every button a new job" width="720">
</p>

<h1 align="center">Your buttons. Your shortcuts.</h1>

<p align="center">
  Double-press for the flashlight. Hold for a screenshot. Make a button do more.<br>
  An Android app for button shortcuts and automations.
</p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=io.github.nicholasarda.keysnap"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" width="200" alt="Get KeySnap on Google Play"></a>
</p>

<p align="center">
  <img src="https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/Nicholas-Arda/KeySnap/badges/installs.json" alt="Downloads">
</p>

<p align="center">
  <b>Android 11+</b> &nbsp; · &nbsp; <b>No ads</b> &nbsp; · &nbsp; <b>No account</b> &nbsp; · &nbsp; <a href="#check-the-code-yourself">Security code you can read</a>
</p>

---

## A button. A shortcut. Done.

<p align="center">
  <img src="store/play-listing/keysnap_01.png" width="32%" alt="Give every button a new job: double-press Volume Down for the flashlight">
  <img src="store/play-listing/keysnap_05.png" width="32%" alt="90+ actions, one press away">
  <img src="store/play-listing/keysnap_06.png" width="32%" alt="Only when you want: time, Wi-Fi, battery, headphones and more">
</p>

<p align="center"><b>With Pro</b></p>

<p align="center">
  <img src="store/play-listing/keysnap_02.png" width="32%" alt="Describe a shortcut in one sentence and get it built">
  <img src="store/play-listing/keysnap_03.png" width="32%" alt="Key capsule: see what just ran, in five styles">
  <img src="store/play-listing/keysnap_04.png" width="32%" alt="Modes: Home, Work, Car. One press switches every shortcut">
</p>

## What you can do

<table>
  <tr>
    <td width="50%"><h3>🔘 Press your way</h3>Single, double or long press, 3 to 5 presses or your own pattern. Combine keys for another shortcut.</td>
    <td width="50%"><h3>⚡ 142 actions</h3>Flashlight, camera, apps, media and more. Chain actions together.</td>
  </tr>
  <tr>
    <td><h3>🕒 Add conditions</h3>Time, Wi-Fi, charging or apps. Automate without pressing a key. Branch with If and Otherwise, or Repeat steps.</td>
    <td><h3>📌 Widgets & tiles</h3>Run shortcuts or switch them on and off from your home screen and Quick Settings.</td>
  </tr>
  <tr>
    <td><h3>🧩 Pick a recipe</h3>Start with a ready-made shortcut. Customize, share or import.</td>
    <td><h3>🎨 Your look</h3>System, light, dark and sepia. OLED option. Pixel, ColorOS, Nothing and One UI styles with Pro. Seventeen languages.</td>
  </tr>
  <tr>
    <td><h3>✨ Describe it <sup>Pro</sup></h3>Type one sentence, get a shortcut. The model runs on your phone.</td>
    <td><h3>💊 Know it worked <sup>Pro</sup></h3>A small capsule shows what just ran. Pixel, ColorOS, Nothing, One UI and HyperOS styles.</td>
  </tr>
  <tr>
    <td><h3>🔁 Modes <sup>Pro</sup></h3>Home, Work, Car. One press switches every shortcut.</td>
    <td><h3>🔒 Stays on your phone</h3>No account, no cloud, no analytics. Its security code is here for you to read.</td>
  </tr>
</table>

### Try this

| Your trigger | Your shortcut |
| :--- | :--- |
| **Double-press Volume Down** | Toggle the flashlight |
| **Hold Volume Up** | Take a screenshot |
| **Double-press Power** | Open the camera with Advanced Mode |
| **Hold a button** | Record audio until you let go |
| **A meeting starts** | Turn on Do Not Disturb |

Some shortcuts need an extra permission or Advanced Mode. Key support varies by device.

## Your first shortcut

1. **Install** [KeySnap from Google Play](https://play.google.com/store/apps/details?id=io.github.nicholasarda.keysnap).
2. **Set up** the accessibility service using the in-app guide.
3. **Pick a recipe** or record a button and choose an action.

**Need more keys?** Optional **Advanced Mode** uses your phone's Wireless Debugging to reach additional buttons and run supported actions through an independent helper.

## Check the code yourself

KeySnap asks for real access to your phone, so you should not have to take our word for what it does with it. This repository holds **every part of KeySnap that has that access**: the permissions, the accessibility service, the notification listener and the Advanced Mode helper. It is the code of **version 1.4.4** on Google Play and is updated with every release.

The rest of the app (its screens, the shortcut editor, recipes, Pro features) only runs inside the limits set here, so it is not published.

| What | Where | What you will find |
|---|---|---|
| Permissions | [`AndroidManifest.xml`](app/src/main/AndroidManifest.xml) | Every permission the app asks for |
| Accessibility service | [`accessibility_service_config.xml`](app/src/main/res/xml/accessibility_service_config.xml), [`KeyMapperAccessibilityService.kt`](app/src/main/java/com/example/service/KeyMapperAccessibilityService.kt) | It can read only the system Settings app (`packageNames="com.android.settings"`), where it finds the Wireless debugging pairing code while you set up Advanced Mode. It listens for button presses and does not ask for text you type on the screen keyboard. |
| Notifications | [`NotificationEventListener.kt`](app/src/main/java/com/example/service/NotificationEventListener.kt) | Notification text is checked in memory against your automations. It is never stored, logged or sent. |
| Advanced Mode setup | [`WirelessAdbManager.kt`](app/src/main/java/com/example/service/adb/WirelessAdbManager.kt), [`AdbStreamClient.kt`](app/src/main/java/com/example/service/adb/AdbStreamClient.kt) | Pairs with your own phone's Wireless debugging. The connection stays on your local network. |
| Advanced Mode helper | [`BridgeController.kt`](app/src/main/java/com/example/service/bridge/BridgeController.kt), [`BridgePayload.kt`](app/src/main/java/com/example/service/bridge/BridgePayload.kt), [`bridge/`](bridge/src/main/java/com/example/bridge) | Reads keys through Android's own `getevent`, read-only. Runs only the shortcuts you made. Switch it off and it deletes itself. |
| Shell commands | [`ShellKeyInjector.java`](bridge/src/main/java/com/example/bridge/ShellKeyInjector.java) | Commands, text and URLs you write go through `runShellUnlogged`: they are never written to a log. |

## Good to know

<details>
<summary><b>Free or Pro?</b></summary>

Free includes **three active shortcuts**, every **home-screen widget** and all **three Quick Settings tiles**. Pro removes the shortcut limit with a **one-time purchase** through Google Play. Pro can also build a shortcut from a plain sentence with an on-device model, downloaded once through Google Play when you choose; you review the result before saving. No ads or subscription.

</details>

<details>
<summary><b>Privacy and permissions</b></summary>

No accounts, analytics or automatic crash uploads. Your key presses and shortcuts are not automatically uploaded. Local actions work offline; network actions and RSS feeds contact the destinations you configure. Pro purchases use Google Play Billing. The optional Pro AI model uses Google Play Asset Delivery and runs offline; typed requests never leave your phone.

The accessibility service reads screen content only from Android's Settings app for pairing setup; it cannot read other apps' screens. Other permissions are requested when a feature needs them.

You can also select KeySnap as your digital assistant in Android settings and assign an **Assistant gesture** shortcut in **Set key**. Available gestures, including holding the power button, depend on the phone. The assistant services do not record audio or read screen contents, and add no microphone permission.

[Privacy policy](https://nicholas-arda.github.io/keysnap-privacy/)

</details>

<details>
<summary><b>Screen off, background use and restarts</b></summary>

Advanced Mode can detect keys with the screen off and run supported actions after the app closes. Actions that need the app or an unlocked screen still have those requirements. Without Advanced Mode, background and screen-off key support depend on Android and your device.

A reboot stops the helper. Optional **Start after restart** brings it back after unlock and Wi-Fi, subject to device restrictions and a valid pairing.

</details>

---

**Need a hand?** [Open an issue](https://github.com/Nicholas-Arda/KeySnap/issues) or email [support@ardasenn.com](mailto:support@ardasenn.com). Include your phone model, Android version and whether Advanced Mode was on.

<p align="center">
  <a href="https://ardasenn.com/keysnap/">Website</a> &nbsp; · &nbsp;
  <a href="https://nicholas-arda.github.io/keysnap-privacy/">Privacy policy</a> &nbsp; · &nbsp;
  <a href="LICENSE">License: published for reading and review</a>
</p>
