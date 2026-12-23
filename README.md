# YShare

Send files, chat, and call phones near you, with no internet, no server and no account.

## What it does

- **Finds nearby phones** on the same Wi-Fi or hotspot. It uses UDP broadcast and NSD/mDNS, and you can also connect by scanning a QR code or typing an address.
- **Sends files of any size and type**: photos, videos, APKs, documents, several at once, a whole folder, or an installed app. Shows progress. If a transfer is cut off, tapping it again picks up where it stopped. Received files go to `Download/YShare`.
- **Chat** one-to-one and in groups, with text, photos and videos, voice messages, camera photos and files. Chats are stored only on the phone.
- **Voice calls** over the local network: 16 kHz PCM over UDP, using the phone's echo canceller, noise suppressor and auto gain where it has them. There are mute and speaker buttons, and the screen turns off at your ear.
- **Bluetooth fallback** for phones that are already paired: chat and small files up to 25 MB. No calls over Bluetooth.
- **No Wi-Fi router?** Use the normal hotspot, or the YShare quick hotspot (Android 8+), which shows a Wi-Fi QR code for the other phone to join.
- **Use it from a laptop**: turn on laptop mode and open the link it shows (`http://<phone-ip>:47323/?k=<secret>`) in any browser on the same Wi-Fi or hotspot. From there you can chat, send files to the phone (drag and drop) and download files from it. The secret code keeps others on the Wi-Fi out, and nothing goes over the internet.
- **Give YShare to a phone that doesn't have it**, offline. A small built-in web link with a QR code lets the other phone join your Wi-Fi or hotspot, scan the code with its camera, and download the APK. You can also send the APK over Bluetooth or any other app.

## Not in v1

Video calls, group calls, Wi-Fi Direct, and encryption on the wire. Anyone on the same Wi-Fi who has YShare can send you things, and you can block a phone from its chat menu.

## Build

GitHub Actions builds `YShare.apk` on every push and publishes it as release `vN`.
