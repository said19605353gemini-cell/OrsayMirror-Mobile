# OrsayMirror-Mobile (Android Ekran & Film Yansıtma APK)

Samsung 2013–2014 **Orsay OS** TV'lerde USB üzerinden çalışan [OrsayMirror](../OrsayMirror) uygulaması için **bilgisayarsız (PC'siz)** doğrudan telefondan ekrana yansıtma ve film oynatma Android uygulamasıdır.

## Nasıl Kullanılır?
1. **Canlı Ekran Yansıtma (VLC, YouTube, Tüm Ekran):**
   - Uygulamayı açıp **EKRANA YANSIT** butonuna basın (veya Android hızlı ayarlar panelinden **Orsay Yansıt** kutucuğuna dokunun).
   - Telefon ekranı anında USB'den çalışan TV uygulamasına aktarılır.
2. **Telefondaki Filmi Doğrudan TV'de Oynatma (Tam Ses + Donanım SEF):**
   - Uygulamadaki **FİLM / VİDEO AÇ VE TV'YE YANSIT** butonundan film seçin, **veya**
   - **VLC / Dosyalar / Galeri** uygulamasında filmin üstünde **Paylaş (Share) → Orsay Mirror** (ya da **Birlikte Aç**) seçin.
   - Film TV'deki donanım SEF oynatıcısında başlar; telefondan `-15 sn`, `Oynat / Duraklat`, `+15 sn`, süre takibi ve ses kontrolü yapılabilir (istenirse **Doğrudan DLNA Gönder** ile Samsung `7676` DLNA'ya da gönderilebilir).

## APK Derleme
Bu proje sıfır harici kütüphane (`android.useAndroidX=false`) kullanır; GitHub Actions [build-apk.yml](.github/workflows/build-apk.yml) veya Android SDK + Gradle 8.7 ile `gradle assembleDebug` çalıştırılarak `OrsayMirror.apk` üretilir.
