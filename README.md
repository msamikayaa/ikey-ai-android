# iKey AI — Yapay zekalı Türkçe Android klavyesi

**iKey AI**, Gboard düzeninde (Türkçe (Türkiye) QWERTY ve Türkçe Q) yazan, **Gemini**, **Groq** ve
**çevrimdışı ML Kit** motorlarını klavyenin içine getiren açık kaynaklı (MIT) bir Android klavyesidir.

## Özellikler

**Klavye**
- **Türkçe (Türkiye) QWERTY** (varsayılan, Gboard ile aynı): ç ğ ı ö ş ü uzun basmayla, Shift + i = İ.
  İsteyen için klasik **Türkçe Q** ve **English (US)** düzenleri.
- Gboard alt sırası: `?123` · `,` · emoji · boşluk · `.` · Enter. Virgüle uzun bas: ayarlar / tek el,
  noktaya uzun bas: noktalama paneli, boşluğa uzun bas: dil seçimi, boşlukta kaydır: imleç.
- **Kaydırarak yazma:** parmağın çizdiği yolu her kelimenin ideal yoluyla şekil ve konum olarak
  karşılaştıran çözücü (SHARK2 yaklaşımı); önceki kelimeyi ve kişisel sözlüğü hesaba katar,
  kaydırırken öneriler canlı güncellenir.
- **Öneriler:** 150 bin Türkçe ve 60 bin İngilizce kelime; klavye yakınlığına göre yazım hatası
  düzeltme (`merhabs` → `merhaba`), kelime bitince sıradaki kelime tahmini, kullandıkça öğrenme.
- **Otomatik düzeltme:** boşluk veya noktalama net yazım hatalarını ve QWERTY'de Türkçe harfleri
  düzeltir (`cok` → `çok`); hemen ⌫ geri alır, yazdığınız hali şeritte tek dokunuşta durur.
- Material You renkleri, açık/koyu ve iOS teması, üç klavye yüksekliği, tek el modu.
- Pano geçmişi (sabitlenmeyenler 1 saatte silinir), metin kısayolları, emoji ve çıkartmalar.

**Yapay zeka** (ücretsiz anahtarlarla)
- Çevir, düzelt, ton değiştir, özel komutlar; Groq Whisper ile sesle yazma.
- Gemini ve Groq anahtarı uygulama içinden alınıp yapıştırılır, bağlantı tek dokunuşla test edilir.
- İnternetsiz TR ↔ EN çeviri (ML Kit). Şifre alanlarında hiçbir şey buluta gitmez.

## Kurulum

1. [Son sürüm](https://github.com/msamikayaa/ikey-ai-android/releases/latest) sayfasından
   `iKeyAI-vX.Y.Z.apk` dosyasını indirip kurun (bilinmeyen kaynaklara izin vermeniz istenir).
2. Uygulamayı açın, klavyeyi etkinleştirin ve seçin.

## Güncelleme

Her sürüm aynı anahtarla imzalanır; yeni APK eskisinin **üzerine kurulur**, ayarlar ve anahtarlar korunur.

- **Uygulama içinden (tek dokunuş):** Ayarlar ekranı yeni sürümü, sürüm notlarını ve APK boyutunu
  gösterir. **Güncelle**'ye dokunun: APK uygulamanın içinde indirilir (ilerleme çubuğu, iptal, kesilirse
  kaldığı yerden devam), boyutu, SHA-256 özeti, paket adı, sürüm kodu ve imzası doğrulanır, ardından
  Android'in kurucusu uygulamayı yerinde günceller. İlk seferde Android, iKey AI için «Bilinmeyen
  uygulamaları yükle» izni ister; izni verip döndüğünüzde kurulum kendiliğinden sürer.
  «Yeni sürümleri denetle» (varsayılan açık) ile uygulama açılışta en fazla 6 saatte bir denetler; menüdeki
  **Güncellemeleri denetle** her zaman çalışır.
- **Otomatik (önerilen):** [Obtainium](https://github.com/ImranR98/Obtainium) uygulamasına
  `https://github.com/msamikayaa/ikey-ai-android` adresini ekleyin. Yeni sürümleri arka planda bulur ve kurar.

## Yeni sürüm yayınlama (geliştirici)

1. `app/build.gradle.kts` içinde `versionCode` değerini 1 artırın, `versionName` değerini yükseltin.
2. İsteğe bağlı sürüm notu: `.github/release-notes/vX.Y.Z.md`.
3. Etiketi gönderin:
   ```bash
   git commit -am "Release vX.Y.Z"
   git tag vX.Y.Z
   git push origin main vX.Y.Z
   ```
4. GitHub Actions testleri çalıştırır, imzalı APK'yı derler ve **Releases** sayfasında yayınlar.

İmza anahtarı bir kez `tools/setup-release-signing.ps1` ile oluşturulur (GitHub gizli değişkenlerini de
ayarlar). **Anahtar dosyasını ve şifresini yedekleyin:** kaybolursa kurulu uygulamalar artık güncellenemez.

## Kaynaktan derleme

```bash
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Sözlük verisi

`app/src/main/assets` içindeki kelime listeleri ve sıradaki kelime tabloları
`tools/build_dictionaries.py` ile üretilir:

- [FrequencyWords](https://github.com/hermitdave/FrequencyWords) (OpenSubtitles 2018 kelime
  sıklıkları, CC BY-SA 4.0): `tr_full.txt`, `en_full.txt`
- [Tatoeba](https://tatoeba.org) cümleleri (CC BY 2.0 FR): `tur_sentences.tsv.bz2`,
  `eng_sentences.tsv.bz2`

```bash
python tools/build_dictionaries.py <indirilen-dosyalar-klasörü>
```

Kaydırma çözücüsünün doğruluğu `GlideDecoderBenchmarkTest` ile ölçülür (gerçek tuş düzeninde
insan benzeri sentetik kaydırmalar).

## Lisans

Kod: [MIT](LICENSE). Sözlük dosyaları: CC BY-SA 4.0 (ayrıntılar:
[DATA_LICENSES.txt](app/src/main/assets/DATA_LICENSES.txt)).
