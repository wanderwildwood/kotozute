<img src="screenshots/icon-512.png" width="96" alt="">

# Messaging

Texts, picture messages and Signal in one inbox, with a page for replying from your computer. For the [Mudita Kompakt](https://mudita.com/products/kompakt/) and other E Ink devices with Android 8 or later.

| | | | |
|---|---|---|---|
| ![The conversation list](screenshots/1-conversations.png) | ![A conversation](screenshots/2-conversation.png) | ![A Signal voice call](screenshots/4-call.png) | ![Writing a reply](screenshots/5-reply.png) |

## Features

- **One inbox:** SMS, MMS and Signal side by side, made for E Ink.
- **Signal:** messages, groups, pictures, reactions and voice calls.
- **Desktop Sync:** read and reply in a browser, served by the phone itself over your VPN.
- **Send later:** schedule texts and Signal messages.
- **Keep it quiet:** mute, archive, block, or be notified only for chats you choose.
- **Bring history:** transfer it when you link, or import a Signal Desktop export.
- **With other apps:** send where you are with Whereabouts, show unread counts with Glance.

Everything it does, in detail: [the guide](docs/GUIDE.md).

## Good to know

- **On a Kompakt, switch Messaging on in DuraSpeed, or texts that arrive while the phone sleeps are lost.** [How to](docs/GUIDE.md#on-a-mudita-kompakt).
- This is an unofficial Signal client, not affiliated with or reviewed by Signal. There are no video calls or group calls.
- Registering a number in the app takes over that Signal account: Signal stops working wherever else it was, and linked devices are dropped.

## Install

Download [kotozute.apk](https://github.com/wanderwildwood/kotozute/releases/latest/download/kotozute.apk) and open it on the phone. For updates, use [InkWell](https://github.com/kongeskog/inkwell) or [Obtainium](https://github.com/ImranR98/Obtainium).

If you have inkMessage+, uninstall it first. Your texts stay on the phone, but its settings are cleared.

## Privacy

The developer collects nothing, with no ads and no tracking. Texts go through your carrier and Signal messages go to Signal's servers, end-to-end encrypted. The full list is in the [privacy policy](PRIVACY.md).

## Building

Needs JDK 21.

```
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
./gradlew :presentation:assembleRelease
```

Without a signing key of your own in `signing/`, the APK comes out unsigned.

## Credits and license

Continues [QKSMS](https://github.com/moezbhatti/qksms) by [Moez Bhatti](https://github.com/moezbhatti), by way of [QUIK](https://github.com/octoshrimpy/quik) by [Marcos Jones](https://github.com/octoshrimpy), and branched from [InkMessage](https://github.com/lamdanAmiti/InkMessage) by [lamdanAmiti](https://github.com/lamdanAmiti). android-smsmms by [Jake](https://github.com/klinker41) and [Luke Klinker](https://github.com/klinker24). libsignal, RingRTC, Signal's service layer and code from Signal Android are by Signal Messenger, LLC (AGPL-3.0). Design follows Mudita's [MMD](https://github.com/mudita). More in [the guide](docs/GUIDE.md#credits).

The app as distributed is [AGPL-3.0-only](LICENSE); the code written for it is AGPL-3.0-or-later. Questions and ideas: [Discord](https://discord.gg/UMW8yJg7dQ).
