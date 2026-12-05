# Garaj Sinema – Android Auto için medya merkezi

Araba ekranında IP TV, Stremio eklentileri, web tarayıcı (YouTube dahil), telefondaki videolar
ve telefon ekranı yansıtma. Her şey araba ekranındaki menüden seçilir; telefona dokunmak gerekmez.
Sürüş fonksiyonu yoktur; **araç hareket ederken kullanılmamalıdır.**

Android 8 – 17 (API 26–37) üzerinde çalışır; Android 17 / Galaxy S24 Ultra + Android Auto 18 ile denendi.

## Özellikler
- **Araba menüsü:** Şimdi oynatılan, IP TV, Stremio, YouTube, Web, Favoriler, Son izlenen,
  Videolarım, Yansıt ve ana menüye sabitlenen web siteleri.
- **Oynatıcı:** YouTube benzeri arayüz — ortada ⏪ ⏯ ⏩, altta süre ve sürüklenebilir çubuk,
  sağa/sola çift dokunma ±15 sn. Oynarken ekran temiz kalır; dokununca kontroller gelir.
- **Kaldığın yerden devam:** Stremio, IP TV filmleri ve videolar kaldığı yerden açılır
  ("Baştan başla" çipiyle). Dizilerde "Devam et" satırı ve izlendi işaretleri.
- **IP TV:** Xtream Codes ya da M3U; gruplar, arama, Kanal −/+.
- **Stremio eklentileri:** `…/manifest.json` adresiyle eklenti ekleyin (telefondan ya da araba
  klavyesinden). Katalog, arama, dizi sezon/bölüm, akış seçimi. HTTP/HLS akışları oynar;
  torrent akışları desteklenmez.
- **Web tarayıcı:** Tablet görünümü, dokunma ve kaydırma, araba klavyesi; YouTube buradan açılır.
- **Telefon ekranı yansıtma:** İzin penceresinde tek uygulama seçilebilir.

## 1) Kurulum
GitHub'daki **Releases** bölümünden en son `GarajSinema-vX.Y.apk` dosyasını indirip telefona kurun.

Kendiniz derlemek isterseniz: depoya her gönderimde **Actions → "APK derle"** çalışır,
**Artifacts** bölümünden `GarajSinema-apk` indirilir. (Alternatif: Android Studio → Build → Build APK.)

## 2) Android Auto'da görünür yapma (bir kerelik)
1. Telefonda Ayarlar → Android Auto.
2. En alttaki "Sürüm" satırına 10 kez dokunun, geliştirici modunu onaylayın.
3. Sağ üstteki üç nokta → Geliştirici ayarları → **Bilinmeyen kaynaklar** işaretleyin.
4. Telefonu arabaya bağlayın; uygulamalar listesinde **Garaj Sinema** çıkar.

## 3) IP TV
Telefonda Garaj Sinema → "IP TV kanalları" → "Hesap ayarları": Xtream Codes bilgileri ya da M3U linki.
Bilgiler yalnızca telefonda saklanır.

## 4) Stremio
Telefonda Garaj Sinema → "Stremio eklentileri" kutusuna eklentinin `manifest.json` adresini yazıp
"Eklentiyi ekle"ye basın. Film/dizi bilgileri için resmi Cinemeta:
`https://v3-cinemeta.strem.io/manifest.json`

## Lisans notu
YouTube akışlarını çözmek için GPL-3 lisanslı NewPipeExtractor kullanılır.
Uygulamayı başkalarıyla paylaşırsanız kaynak kodunu da GPL-3 ile paylaşmanız gerekir.
