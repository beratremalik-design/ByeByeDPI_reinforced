<div align="center">
  <p>
    <img src="logo2.png" alt="ByeByeDPI Reinforced logosu" width="200" />
  </p>
  <h1>ByeByeDPI-REINFORCED</h1>
  <p>
    <b>ByeDPI'nin güçlendirilmiş Android sürümü</b><br>
    TSPU adaptasyonuna karşı rastgeleleştirme · bağlantı başına çekirdek jitter'ı · strateji otomatik seçimi · X2 tanılama
  </p>
  <p>
    <a href="#özellikler">Özellikler</a> ·
    <a href="#kullanım">Kullanım</a> ·
    <a href="#derleme">Derleme</a> ·
    <a href="#sürüm-geçmişi">Sürüm geçmişi</a> ·
    <a href="#bağımlılıklar">Bağımlılıklar</a>
  </p>
  <p>
    <a href="#sürüm-geçmişi"><img src="https://img.shields.io/badge/s%C3%BCr%C3%BCm-2.0.0%20%282000%29-8CD09F?style=flat-square" alt="Sürüm 2.0.0 (2000)" /></a>
    <a href="#özellikler"><img src="https://img.shields.io/badge/%C3%A7ekirdek-byedpi%2017.3%20%2B8%20se%C3%A7enek-171112?style=flat-square" alt="byedpi çekirdek 17.3 + 8 seçenek" /></a>
    <img src="https://img.shields.io/badge/platform-Android-FBACBC?style=flat-square" alt="Android" />
    <img src="https://img.shields.io/badge/tan%C4%B1lama-X2%20protokol%C3%BC-8CD09F?style=flat-square" alt="X2 tanılama" />
    <img src="https://img.shields.io/badge/lisans-GPL--3.0-171112?style=flat-square" alt="GPL-3.0" />
    <img src="https://img.shields.io/badge/fork-romanvht%2FByeByeDPI-171112?style=flat-square" alt="romanvht/ByeByeDPI fork'u" />
  </p>
  <p>
    <a href="README.md">Русский</a> |
    <a href="README-en.md">English</a> |
    Türkçe
  </p>
</div>

---

## Bu nedir

Tüm trafiği kendi üzerinden yönlendiren [ByeDPI](https://github.com/hufrea/byedpi) motorunu yerel olarak çalıştıran bir Android uygulaması.

Bu, [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI) deposunun bir fork'u: 1.8.2 (1820) tabanının üzerine **46 commit**, byedpi çekirdeği 17.3 (`ba53229`). Güncel sürüm — **2.0.0 (2000)**, 04.12.2026 tarihinde güncellendi.

> **Bu bir VPN değildir.** Uygulama, Android'in VPN modunu yalnızca yerel motor için bir trafik yönlendirme kabuğu olarak kullanır — hiçbir şey uzak sunuculara gönderilmez. Trafik şifrelenmez, gerçek IP adresi gizlenmez: sağlayıcı yalnızca site düzeyindeki görünürlüğü kaybeder.

Kararlı çalışma için ayarların değiştirilmesi gerekebilir — ayrıntılar [ByeDPI belgelerinde](https://github.com/hufrea/byedpi/blob/main/README.md).

## Neden "güçlendirilmiş"

TSPU (Rus sağlayıcıların trafik kontrolü DPI ekipmanı) artık yalnızca engellemiyor, aynı zamanda **adaptasyon** da yapıyor: hız, ritim ve paket sayısındaki örüntüleri arar, tekrarlanan bypass şablonuna "alışır". REINFORCED'in cevabı — tek bir strateji satırını değiştirmeden her düzeyde öngörülemezlik:

| Düzey | Ne rastgeleleştirilir |
|---|---|
| Paket | fake TLS kaydının boyutu ve içeriği |
| Bağlantı | split konumları, fake TTL, tlsrec konumları, havuz SNI seçimi |
| Oturum | her motor başlangıcında strateji şablonunun seed ile yeniden boyanması |
| Kontrol | X2 protokolü: strateji başına iki koşu — TSPU adaptasyonunun tespiti |

Tüm yeni mekanizmalar varsayılan olarak kapalıdır ve anahtarlarla açılır; referans tanılama koşuları hiçbir zaman rastgeleleştirilmez.

## Özellikler

### Temel (ByeDPI'den devralınan)

* Cihaz açılışında servis otomatik başlatma
* Komut satırı parametre listelerinin kaydedilmesi
* Geliştirilmiş Android TV/BOX uyumluluğu
* Uygulama bazında ayrık tünel oluşturma
* Ayarların içe/dışa aktarılması

### Bypass çekirdeği — C motorunda 8 yeni seçenek

| Seçenek | Ne yapar |
|---|---|
| `-n pool` | fake SNI, gömülü "beyaz" alan adları havuzundan seçilir: google.com, ya.ru, microsoft.com, huggingface.co |
| `-Q m=N:M` | her istekte rastgele fake TLS kaydı boyutu; `-Qr` ile ayrıca rastgele dolgu |
| `-J N` | bağlantı başına split konumlarının yarı-rastgele kayması — kesin ofsetlere bağlı DPI imzaları "kör" olur |
| `-k` / `--drop-quic` | yalnızca UDP/443'ün sessiz düşürülmesi: QUIC, savunma katmanlarının çalıştığı TCP/TLS'ye geri döner; DNS (UDP/53) ve diğer UDP çalışmaya devam eder |
| `--split-jitter N` | split konumlarının global bağlantı başına jitter'ı, `-J`'ye eklemeli |
| `--fake-ttl-rand MIN:MAX` | bağlantı başına rastgele fake TTL (sticky) |
| `--tlsrec-jitter N` | tlsrec konumlarının jitter'ı, split jitter'ından dekorrele |
| `--pool-random conn` | her paket başına seçim yerine tüm bağlantı için havuzdan tek SNI |

### Otomatik seçim ve rotasyon

* Uygulamaya gömülü **30 stratejilik pak** (A1..C10 kodları) — satırlar kodlanmış
* Ana ekrandaki **"Otomatik seçim" düğmesi**: pak koşusu → en iyi strateji → VPN'in açılması
* **Dinamik havuz üzerinden rotasyon**: seçimden sonra yalnızca "maksimum − 1" puan alan stratejiler döner — engelleme hiçbir şeye "alışmasın" diye
* Sessiz uygulama yalnızca varsayılan satırın veya önceki otomatik seçilen satırın üzerine; her başlangıçta sessiz otomatik testler varsayılan olarak kapalıdır
* Manuel mod yerinde: düğmeye uzun basma veya "Seçim ayarları"

### Rastgeleleştirme (chaos)

* **"Rastgeleleştirme" anahtarı**: her motor başlangıcında strateji şablonu oturum seed'i ile yeniden boyanır — split konumları ±2–3 bayt, 10–14 split, `-Q m=` sınırları [200..700] içinde, beyaz havuzdan rastgele SNI, `-t`/`-J` sapmaları
* **"Çekirdek jitter'ı (deneysel)" anahtarı**: çalışan başlatma komutuna `--split-jitter 2 --fake-ttl-rand 4:12 --tlsrec-jitter 2 --pool-random conn` eklenir; çekirdek bayrakları kabul etmezse — bayraksız tek bir yeniden deneme ve dürüst bir toast
* Garantiler: youtubei grupları hiçbir zaman yeniden boyanmaz, ortak `-An` dolgusu bayt bayt korunur, split merdiveninin ilk 4 tokeni korunur; yeniden boyanan şablon aynı ayrıştırıcıyla doğrulanır — hata durumunda orijinal satıra geri dönüş
* X2 raporunda her şey görünür: "Rastgeleleştirme: ON, seed=…" satırı, "A1+chaos" etiketi

### X2 tanılama

* **X2 protokolü** — strateji başına iki koşu: koşuların karşılaştırılması TSPU adaptasyonunu tespit eder
* 27 alan adı denetleyicisi + video başlangıç provası (6 başlangıç-kritik alan adı) + DNS zamanlamaları
* Tam pak koşusu foreground serviste ilerler: katlanmayı, ekran döndürmeyi ve Doze'u atlatır; ana ekranda "Test sürüyor" bandı
* Raporlar `X2_diagnostic_tests` içinde rotasyonla saklanır (50 koşu); kopyalama ve paylaşma manuel — uygulama kendisi hiçbir şey göndermez
* Rapor gizliliği: strateji yalnızca kod olarak gösterilir — IMEI, coğrafi konum, SSID veya cihaz modeli yok

### Gizlilik

* Pak satırları kodlanır (Base64 üzerinde XOR) — strings ve jadx ne argümanları ne de alan adlarını bulur
* Ayarların dışa aktarımı strateji satırlarını ayrı bir maskeyle maskeler; içe aktarım her iki formatı da anlar
* Google bulut yedekleri açıkça devre dışıdır (`data_extraction_rules` "hiçbir şeyi" yedeklemez)
* Uygulama modu — yalnızca beyaz liste; ayrıca yasak paketler listesi: bir dizi uygulama TSPU tarafından "uygulama + bypass" bağlantısı üzerinden korele edilir, bu yüzden onlara bypass hiç verilmez
* Tanılamanın sıfır ağ izi: raporlar yalnızca manuel olarak iletilir

### Arayüz

* Punk güç düğmesi: kırmızı (sola bakar) = durduruldu, yeşil (sağa bakar) = çalışıyor, dokunmada anında flaş
* Palet tüm pencerelerde motor durumuna göre yeniden boyanır: arka plan `#002009`/`#171112`, vurgular `#8CD09F`/`#FBACBC`
* 5 yerel ayar: ru, en, tr, kk, vi (Kazakça çevirisi ana dili konuşan biri tarafından gözden geçirilmedi — düzeltmelere açığız)

## Kullanım

1. APK'yı kurun ve sistem istemini kabul etmek için bir kez VPN'e bağlanın.
2. "Otomatik seçim"e basın — uygulama strateji paketini koşacak ve en iyisini açacaktır.
3. İstenirse ayarlarda "Rastgeleleştirme" ve "Çekirdek jitter'ı"nı açın.

* Otomatik başlatmanın çalışması için ayarlarda ilgili öğeyi açın: cihaz açılışında servis kendiliğinden başlar (VPN/Proxy — ayarlara bağlı olarak).
* Topluluk rehberi — [ByeByeDPI-Manual](https://byebyedpi.xyz).
* Sorun mu buldunuz? Ayarlar → Tanılama → koşu → "Kopyala"/"Paylaş" — ve raporu bir [issue](https://github.com/beratremalik-design/ByeByeDPI_reinforced/issues)'ya ekleyin.

## Derleme

1. Depoyu submodule'lerle birlikte klonlayın:

```bash
git clone --recurse-submodules https://github.com/beratremalik-design/ByeByeDPI_reinforced.git
```

2. Depo kökünden derleme betiğini çalıştırın:

```bash
./gradlew assembleRelease
```

3. APK `app/build/outputs/apk/release/` içinde olacak

> P.S.: hev_socks5_tunnel Windows altında derlenmez — WSL kullanın.

## SHA-256 imzası

SHA-256:

```
77:45:10:75:AC:EA:40:64:06:47:5D:74:D4:59:88:3A:49:A6:40:51:FA:F3:2E:42:F7:18:F3:F9:77:7A:8D:FB
```

## Sürüm geçmişi

**2.0.0 (2000)** — W serisi (telefon testlerine göre cilalama), P9 (oturum rastgeleleştirmesi) ve P10 (bağlantı başına çekirdek jitter'ı).

**1.9.9 (1990)** — ilk fonksiyonel blok: kontrol listesi temizliği, varsayılan SNI, strateji paketi + otomatik seçim, tanılama, UX ve gizlilik cilası (D ve U serileri).

| Seri | Nedir |
|---|---|
| öneksiz | C çekirdeği byedpi değişiklikleri: `-n pool`, `-Q msize`, `-J jitter` |
| D1–D5 | kontrol listesi temizliği, varsayılan SNI, strateji paketi + otomatik seçim, video başlangıç provası |
| P8 | noktasal motor yaması: seçici QUIC düşürme (`--drop-quic`) |
| F1 | derleme düzeltmesi |
| U1–U9 | UX ve gizlilik cilası: markalaşma, strateji kodları, varsayılanlar, ayarlarda tanılama, rapor depolama |
| W1–W12 | telefon testlerine ve X2 metodolojisine göre cilalama |
| P9 | strateji şablonlarının oturum rastgeleleştirmesi (chaos) |
| P10 | bağlantı başına çekirdek jitter'ı: 4 global seçenek + fallback'li anahtar entegrasyonu |

<details>
<summary><b>W serisi — 2026-11-29 tarihli "Eksiklik listesi"nin 11 maddesi + düzeltmeler</b></summary>

| Yama | Yapılan |
|------|-------------|
| W1 | Foreground serviste X2 tanılama (dataSync + wake lock + ilerleme bildirimi): ekrandan ayrılma, döndürme ve Doze artık tam paketi kesmiyor; son rapor işaretçisi yeniden başlatmayı yaşıyor; ana ekranda "Test sürüyor" bandı |
| W2 | Strateji gösterimi: `{sni}` ters değişimi yalnızca `-n` argümanında; tek seferlik legacy geçmişi migrasyonu — pakla eşleşen kayıtlar kodlarla gösterilir |
| W3 | Ayar dışa aktarımı: applicationId nötr bir marka işaretiyle değiştirilir; strateji satırları kodlanır (XOR+Base64); içe aktarım her iki formatı da anlar |
| W4 | Son seçimin puanlarından oluşturulan dinamik havuz üzerinden rotasyon (puan ≥ maks−1, pak sırasıyla); anahtar varsayılan olarak açık, ilk seçimden sonra devreye girer |
| W5 | Ana ekranda "Otomatik seçim" düğmesi: pak koşusu → en iyi → VPN açılır; manuel mod kalır (uzun basma / "Seçim ayarları") |
| W6 | Uygulama modu — yalnızca beyaz liste (seçimi koruyarak non-whitelist kurulumların tek seferlik migrasyonu); yasak paketler listesi (`forbidden_packages.txt`) |
| W7 | "Hakkında" metni — dürüst ifade (VPN değil, trafik şifrelenmez, IP gizlenmez) |
| W8 | kk/tr/vi dillerine satır çevirileri (en'de atlanan +68 satır); Kazakça ana dili konuşanı tarafından gözden geçirilmedi — düzeltmelere açığız |
| W9 | Sürüm 2.0.0 (2000) |
| W-fix1 | Telefon duman testi düzeltmeleri (30.11): tam otomatik seçim döngüsü artık gerçekten bağlanıyor — TestService durumunun `onPackTestCompleted`'dan önce sıfırlanması, `isRunning` guard'ı artık bağlantıyı boğmuyor |
| W10 | Ana pencerede punk tasarım: ana düğme — iki punk sanat eseri (kırmızı sola bakar = kapalı; aynalanmış yeşil sağa bakar = açık), crossfade, alfa flaşı ve scale pulse ile; pencere motor durumuna göre yeniden boyanır |
| W10-flash | Dokunmada anında parlak flaş: iyimser UI broadcast'i beklemeden dokunma karesinde çalışır |
| W10-flash2 | Tıklama başına tam bir flaş: ripple kaldırıldı, zaten gösterilen durumun tekrarı animasyonu kesmez |
| W12 | Ana pencere başlığı "BBDPI - REINFORCED"; mod soneki olmayan durum satırı (tek bir Bağlı/Bağlı Değil çifti) |
| W11 | Tüm pencerelerde punk paleti: içerik şişirmeden önce PunkOn/PunkOff katmanı — ekranlar, preference parçaları, item layout'ları ve diyaloglar paleti miras alır; pencere kromu programatik olarak boyanır; Material3 DynamicColors etkisizleştirildi |

Madde 1 (vivo'da bildirim simgesi önbelleği) — seri dışı, kabuk önbelleğinin temizlenmesiyle kapatıldı (duman testi 30.11).

</details>

<details>
<summary><b>P9 serisi — oturum rastgeleleştirmesi (4 commit, 02.12.2026)</b></summary>

Serinin anlamı: TSPU her başlangıçta aynı strateji şablonunu görür — P9 her başlangıcı güvenli sınırlar içinde biraz farklı yapar; referans tanılama koşuları hiçbir zaman rastgeleleştirilmez.

| Yama | Yapılan |
|------|-------------|
| P9/1 | StrategyRandomizer.kt: seed ile şablon yeniden boyama — konum jitter'ı ±2–3 bayt (offsets [1..38] içinde), 10–14 split, `-Q m=` sınırları [200..700] içinde, beyaz SNI havuzu, `-t`/`-J` sapmaları; şablona geri dönüşlü simetrik doğrulama; ayrıca `-H`'deki ":"-öneki hatası düzeltildi |
| P9/2 | "Rastgeleleştirme" (varsayılan OFF) ve "Çekirdek jitter'ı (deneysel)" anahtarları; bölüm satırları 5 yerel ayarda; ikisi de OFF — bayt bayt önceki davranış |
| P9/3 | StrategyChaos.kt: her motor başlangıcında SecureRandom seed → prefs (`byedpi_chaos_last_seed`); çalışan başlatma kancası — tek yeniden boyama noktası; pak koşuları açık komutla kancayı geçmez (referans) |
| P9/4 | Rastgeleleştirme açıkken tek X2: tüm test için tek seed, raporda "Rastgeleleştirme: ON, seed=…" satırı, "A1+chaos" etiketi, ayar özetinde "+chaos" soneki |

</details>

<details>
<summary><b>P10 serisi — bağlantı başına çekirdek jitter'ı (5 commit, 04.12.2026)</b></summary>

Serinin anlamı: TSPU kararlı bağlantı başına örüntülere adapte olur — sabit fake TTL, her zaman aynı havuz SNI'sı, kesin split ve tlsrec konumları. P10, tek bir strateji satırını değiştirmeden çekirdek düzeyinde bu eksenlerin her birine öngörülemezlik ekler.

| Yama | Yapılan |
|------|-------------|
| P10/1 | `--split-jitter N` — split konumlarının global bağlantı başına jitter'ı (`-J`'ye eklemeli, toplam genlik 255 ile sınırlı; 0 = önceki davranış) |
| P10/2 | `--fake-ttl-rand MIN:MAX` — bağlantı başına rastgele fake TTL (bağlantının tüm fake'leri için sticky), `-t`'yi geçersiz kılar; yalnızca TCP fake'leri |
| P10/3 | `--tlsrec-jitter N` — tlsrec konumlarının bağlantı başına jitter'ı, ayrı hash aralığı — split jitter'ından dekorrele |
| P10/4 | `--pool-random conn/fake` — bağlantı başına sticky havuz SNI'sı (conn) veya her fake paketi için (fake — önceki davranış, artık açık) |
| P10/5 | Entegrasyon: çalışan başlatmaya `--split-jitter 2 --fake-ttl-rand 4:12 --tlsrec-jitter 2 --pool-random conn` eklenir; fallback — bayraksız tek bir yeniden deneme (aynı seed), anahtar kendini kapatır, "jitter desteği olmayan çekirdek" toast'ı; X2 raporuna "Çekirdek jitter'ı: ON (split±2, ttl 4..12, tlsrec±2, pool:conn)" satırı eklenir |

</details>

## Bağımlılıklar

* [ByeDPI](https://github.com/hufrea/byedpi) — bypass motoru
* [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)

## Teşekkürler

* [hufrea](https://github.com/hufrea) — [ByeDPI](https://github.com/hufrea/byedpi) için
* [romanvht](https://github.com/romanvht) — bu fork'un temeli olan [ByeByeDPI](https://github.com/romanvht/ByeByeDPI) için
* [dovecoteescapee](https://github.com/dovecoteescapee) — ilk [ByeDPIAndroid](https://github.com/dovecoteescapee/ByeDPIAndroid) uygulaması için

## Lisans

[GNU GPL-3.0](LICENSE) — temel projede olduğu gibi.
