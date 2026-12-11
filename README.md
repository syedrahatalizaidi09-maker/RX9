# RX9 Proxy

Browsec jaisi Android proxy app — duniya ke kisi bhi mulk ka server ek tap par.

## Features
- **🔒 Secure mode (naya, default)**: encrypted VPN (SSTP, port 443) — free [VPN Gate](https://www.vpngate.net) servers (University of Tsukuba, Japan). Internet provider sites nahi dekh sakta, is liye **blocked sites khulti hain**
- **🌐 Free Proxy mode**: poori duniya ke ~250 countries (search ke saath), Popular list, aur **Auto (Fastest)**
- Bara **Connect button** (Browsec style) — connect, connecting animation, connected timer, ping, data used
- **Per-app proxy**: "All apps" ya **"Only selected apps"** — jitni marzi apps select karein (Chrome, YouTube, WhatsApp...), baqi apps normal internet par chalengi
- **Change server** button + server band ho to **khud agla server** pakar leta hai
- **My Server**: apna SOCKS5 / HTTP server bhi laga sakte hain (`socks5://user:pass@host:port`)
- Notification se Disconnect / Next server

## Kaise kaam karta hai
1. Mulk chunne par app free public proxy lists (proxifly, proxyscrape, geonode) se us mulk ke servers laati hai
2. Har server ko asli HTTPS connection se test karti hai (jo server HTTPS mein gadbad kare wo reject)
3. Sab se tez server se Android VPN tunnel banti hai — sirf aap ki chuni hui apps ke liye
   (engine: [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel), MIT)

## Note
- Free public servers kabhi slow / band ho jate hain; kuch mulkon ke free servers kabhi kabhi milte hi nahi. Tab **Auto** ya dusra mulk try karein.
- Free servers par banking / passwords use na karein. Behtar speed ke liye **My Server** mein apna server lagayein.

## APK
GitHub par **Actions** tab → latest "Build RX9 APK" → **RX9-apk** download karein.
