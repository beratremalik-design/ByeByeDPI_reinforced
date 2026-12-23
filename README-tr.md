<div align="center">
  <p>
    <img src="logo2.png" alt="ByeByeDPI Reinforced logosu" width="200" />
  </p>
  <h1>ByeByeDPI-REINFORCED</h1>
  <p>
    <b>ByeDPI'nin güçlendirilmiş Android sürümü</b><br>
    TSPU adaptasyonuna karşı rastgeleleştirme · bağlantı başına çekirdek jitter'ı · strateji otomatik seçimi · ağ profilleri · X2 tanılama
  </p>
  <p>
    <a href="#özellikler">Özellikler</a> ·
    <a href="#kullanım">Kullanım</a> ·
    <a href="#derleme">Derleme</a> ·
    <a href="#sürüm-geçmişi">Sürüm geçmişi</a> ·
    <a href="#bağımlılıklar">Bağımlılıklar</a>
  </p>
  <p>
    <a href="#sürüm-geçmişi"><img src="https://img.shields.io/badge/s%C3%BCr%C3%BCm-2.1.0%20%282010%29-8CD09F?style=flat-square" alt="Sürüm 2.1.0 (2010)" /></a>
    <a href="#özellikler"><img src="https://img.shields.io/badge/%C3%A7ekirdek-byedpi%2017.3%20%2B9%20se%C3%A7enek-171112?style=flat-square" alt="byedpi çekirdek 17.3 + 9 seçenek" /></a>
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

Bu, [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI) deposunun bir fork'u: 1.8.2 (1820) tabanının üzerine **87 commit**, byedpi çekirdeği 17.3 (`ba53229`). Güncel sürüm — **2.1.0 (2010)**, 23.12.2026 tarihinde güncellendi.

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

### Bypass çekirdeği — C motorunda 9 yeni seçenek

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
| `--doh <url>` | hedefin DNS çözümlemesi doğrudan çekirdekte DNS-over-HTTPS üzerinden (RFC 8484): zorunlu sertifika doğrulaması (gömülü kökler + sistem deposu, güvensiz mod yok), yanıt önbelleği, sistem getaddrinfo'suna fallback — bayrak çözümlemeyi asla bozmaz |

### Otomatik seçim ve rotasyon

* Uygulamaya gömülü **22 stratejilik standart S paketi** (№1..№22 kodları) — satırlar kodlanmış; otomatik seçimi, rotasyonu ve tüm ekranlardaki etiketleri yönetir
* Ana ekrandaki **"Otomatik seçim" düğmesi**: pak koşusu → en iyi strateji → VPN'in açılması; "Kendi listeniz" boş değilken — kaynak diyaloğu ("Kendi stratejileriniz" veya "Standart stratejiler")
* **Dinamik havuz üzerinden rotasyon**: seçimden sonra yalnızca son koşunun listesinde "maksimum − 1" puan alan stratejiler döner — engelleme hiçbir şeye "alışmasın" diye
* Sessiz uygulama yalnızca varsayılan satırın veya önceki otomatik seçilen satırın üzerine; her başlangıçta sessiz otomatik testler varsayılan olarak kapalıdır
* Manuel mod yerinde: düğmeye uzun basma veya "Seçim ayarları"
* 30 stratejilik eski paket (A1..C10) tanılamada kaldı: tam X2 koşusu, tekil test ve eski ağ profillerinin okunması

### Seçim modları

Ana ekrandaki "Düzenleyici" düğmesi artık **"Seçim modları"** merkezi — tek bir strateji seçim bölümü:

* **Standart liste** — geçerli ağ için S paketi puanları: en iyi üstte, geçerli olan işaretli, test edilmemişler gri ve tıklanamaz; test edilmişe dokunuş → onay → otomatik seçimle aynı kontürle uygulama (ağ profili, motorun yeniden başlatılması)
* **Kendi listeniz** — kendi komut satırlarınız: söz dizimi doğrulaması, yinelenmelerin ayıklanması, açma/kapama anahtarları; devre dışı satırlar koşularda atlanır; koşu tamamen başarısız olduğunda — "En iyi strateji X olasılıktan N puan aldı" diyaloğu
* **Deneysel testler** — kendi stratejileriniz için laboratuvar: seçilen kümenin tekil veya çoklu koşusu (etkin "Kendi listeniz" satırları c1..cN + doğrudan ekranda eklenen oturumluk satırlar); canlı bir göstergeli laboratuvar seçenekleri kartı (DoH, stratejiler arası duraklamalar, rastgeleleştirme, çekirdek jitter'ı) — seçenekler yalnızca laboratuvar koşusunu yönetir, çalışan anahtarlara ve motora asla dokunmaz; en iyi sonuç vurgulanır; her sonuç satırında "Kendi listenize ekle" onay kutusu
* **Tanı listesi** — tamamlanan son tam X2 koşusunun A1..C10 puanları, yalnızca görüntüleme + "Tanılamayı aç" düğmesi
* **Komut satırı düzenleyici** — eskisi gibi

### Ağ profilleri

Stratejiler ve anahtarlar ağa bağlanır ve kendiliğinden uygulanır:

* **Coğrafi konum olmadan** ağ kimliklendirme: Android 13+ — "Yakındaki cihazlar" izniyle SSID (neverForLocation bayrağıyla — koordinatlar okunmaz), Android 9–12 — hiçbir izin gerektirmeyen ağ parmak izi (ağ geçidi/önek/DNS, `net:…` anahtarı); aynı yönlendiriciler manuel isimlerle ayırt edilir
* Profil, strateji kodunu / kendi satırınızı, rotasyon havuzunu, rastgeleleştirme / çekirdek jitter'ı / DoH / DNS anahtarlarını ve otomatik seçim meta verilerini saklar; motor başlangıcında ve Wi-Fi değişiminde, uygulamayı yeniden açmadan uygulanır
* Ana pencerede "Bağlandı - profil …" satırı (dokunuş profilleri açar); profil kartları: "Uygula / Geçerli ayarlardan üzerine yaz / Sil", geçerli ayarların profil olarak kaydedilmesi
* **Dışa/içe aktarma** — ayarlarla aynı json kapsayıcısı: çakışma diyaloğuyla içe aktarma, sıkı parmak izi doğrulamalı yeni ağ diyaloğunda "Profilleri içe aktar", toplu içe aktarma; doğrudan "Ağ profilleri" ekranından dışa aktarma — karttaki düğme, "⋮ → Profilleri dışa aktar" (çoklu seçim), "Dosyaya kaydet…" veya "Paylaş…" (Telegram "Kaydedilen mesajlar")
* Varsayılan dosya adı = **profil adları** (`Asus-12.json`, `Asus-12_Tp-Link_45.json`): öneksiz, liste sırasıyla, yinelenen adlar ayıklanır, dosya sistemlerine uygun temizleme (geçersiz karakterler → "_", Windows'un rezerve adları korunur), Kiril alfabesini ve emoji'yi asla ortadan kesmeyen 250 baytlık UTF-8 sınırı

### Ağ sağlığı

* **Pasif trafik izleyici**: gelen hız çekirdek sayaçlarından hesaplanır (1 Hz, sıfır giden paket — izleyici fiziksel olarak bir işaret feneri olamaz); ana pencerede DROP (baz çizgiye göre kalıcı hız düşüşü) ve STALL (talep canlıyken trafiğin durması) bantları, bölüm başına en fazla bir olay
* **Motor başlangıcından sonra prova**: çalışan motor üzerinden kısa bir ağırlıklı alan adları + RTT koşusu; "DPI yeniden yapılandırıldı" kararı → otomatik seçimi çalıştırma tavsiyesi, bayat profil ipucu; sessizlik ağın sağlıklı olduğu anlamına gelir; işaret-feneri karşıtı prova politikası — provalar ritmik değildir
* **"Ağ sağlığını kontrol et"** menü öğesi: karar + son 10 aktif dakikanın pasif gelen hızı medyanı

### Rastgeleleştirme (chaos)

* **"Rastgeleleştirme" anahtarı**: her motor başlangıcında strateji şablonu oturum seed'i ile yeniden boyanır — split konumları ±2–3 bayt, 10–14 split, `-Q m=` sınırları [200..700] içinde, beyaz havuzdan rastgele SNI, `-t`/`-J` sapmaları
* **"Çekirdek jitter'ı (deneysel)" anahtarı**: çalışan başlatma komutuna `--split-jitter 2 --fake-ttl-rand 4:12 --tlsrec-jitter 2 --pool-random conn` eklenir; çekirdek bayrakları kabul etmezse — bayraksız tek bir yeniden deneme ve dürüst bir toast
* Garantiler: youtubei grupları hiçbir zaman yeniden boyanmaz, ortak `-An` dolgusu bayt bayt korunur, split merdiveninin ilk 4 tokeni korunur; yeniden boyanan şablon aynı ayrıştırıcıyla doğrulanır — hata durumunda orijinal satıra geri dönüş
* X2 raporunda her şey görünür: "Rastgeleleştirme: ON, seed=…" satırı, "№N+chaos" etiketi (eski satırlar — "A1+chaos")

### X2 tanılama

* **X2 protokolü** — strateji başına iki koşu: koşuların karşılaştırılması TSPU adaptasyonunu tespit eder
* 27 alan adı denetleyicisi + video başlangıç provası (6 başlangıç-kritik alan adı) + DNS zamanlamaları
* Tam pak koşusu foreground serviste ilerler: katlanmayı, ekran döndürmeyi ve Doze'u atlatır; ana ekranda "Test sürüyor" bandı
* Rapor başlığı koşunun ortamını taşır: DNS modu (private-DNS), fake-SNI, ağ kimliklendirme (nearby/parmak izi/varsayılan) ve depolama kendi kendine kontrolü
* Raporlar `X2_diagnostic_tests` içinde rotasyonla saklanır (50 koşu); kopyalama ve paylaşma manuel — uygulama kendisi hiçbir şey göndermez
* Rapor gizliliği: strateji yalnızca kod olarak gösterilir — IMEI, coğrafi konum, SSID veya cihaz modeli yok

### Gizlilik

* Pak satırları kodlanır (Base64 üzerinde XOR) — strings ve jadx ne argümanları ne de alan adlarını bulur
* Ayar ve profil dışa aktarımı strateji satırlarını ayrı bir maskeyle maskeler (yalnızca Standart liste — kendi satırlarınız düz metinle gider); içe aktarım her iki formatı da anlar
* Coğrafi konum olmadan ağ kimliklendirme: `ACCESS_FINE_LOCATION` asla istenmez — Android 13+ neverForLocation bayrağıyla "Yakındaki cihazlar" iznini kullanır, Android 9–12 hiçbir izne ihtiyaç duymaz; koordinatlar asla okunmaz ve saklanmaz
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
4. Stratejileri ağlarınıza bağlayın: ana penceredeki profil satırı veya "Ayarlar → Ağ profilleri". Yeni bir cihaza taşımak için — "⋮ → Profilleri dışa aktar" → Telegram → yeni cihazda "⋮ → Profilleri içe aktar".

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

**2.1.0 (2010)** — uçtan uca ağ profilleri ve birleşik "Seçim modları" merkezi: P11 serisi (çekirdek DoH çözümleyicisi), P15/P16 (ağ profilleri ve ağ sağlığı), D2–D4 (coğrafi konum olmadan ağ kimliklendirme, standart S paketi, ağ sağlığı v2, pasif trafik izleyici) ve D-5 (Seçim modları: Standart/Kendi/Deneysel/Tanı listeleri; ağ profillerinin dışa/içe aktarılması).

**2.0.0 (2000)** — W serisi (telefon testlerine göre cilalama), P9 (oturum rastgeleleştirmesi) ve P10 (bağlantı başına çekirdek jitter'ı).

**1.9.9 (1990)** — ilk fonksiyonel blok: kontrol listesi temizliği, varsayılan SNI, strateji paketi + otomatik seçim, tanılama, UX ve gizlilik cilası (D ve U serileri).

| Seri | Nedir |
|---|---|
| öneksiz | C çekirdeği byedpi değişiklikleri: `-n pool`, `-Q msize`, `-J jitter` |
| D1–D5 (1.9.9) | kontrol listesi temizliği, varsayılan SNI, strateji paketi + otomatik seçim, video başlangıç provası |
| P8 | noktasal motor yaması: seçici QUIC düşürme (`--drop-quic`) |
| F1 | derleme düzeltmesi |
| U1–U9 | UX ve gizlilik cilası: markalaşma, strateji kodları, varsayılanlar, ayarlarda tanılama, rapor depolama |
| W1–W12 | telefon testlerine ve X2 metodolojisine göre cilalama |
| P9 | strateji şablonlarının oturum rastgeleleştirmesi (chaos) |
| P10 | bağlantı başına çekirdek jitter'ı: 4 global seçenek + fallback'li anahtar entegrasyonu |
| P11 | çekirdek DoH çözümleyicisi: `--doh` (RFC 8484, mbedTLS), zorunlu sertifika doğrulaması, getaddrinfo fallback |
| P15 | ağ profilleri: depolama, otomatik uygulama, kart ekranı |
| P16 | ağ sağlığı dedektörü: motor üzerinden alan adı provası, bantlar, menü öğesi |
| D2 | coğrafi konum olmadan ağ kimliklendirme (Nearby / parmak izi), ana pencerede profil satırı, Wi-Fi değişim takibi |
| D3 | standart S paketi (22, №1..№22) pak-30'nun yerine; otomatik seçim kaynak diyaloğu; birleşik strateji etiketi |
| D4 + D4fix | ağ sağlığı v2 (6 alan adı + RTT), koşu hijyeni, DNS etiketleri; profil ağı takip eder, pasif trafik izleyici (0 giden paket) |
| D-5 | "Seçim modları" merkezi: Standart/Kendi/Deneysel/Tanı listeleri; ağ profillerinin dışa/içe aktarılması (fix1 — ekran ve Telegram'dan dışa aktarma; fix2 — dosya adı = profil adları) |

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

<details>
<summary><b>P11 serisi — çekirdekte DNS-over-HTTPS (4 commit, 07.12.2026)</b></summary>

Serinin anlamı: Motor varsayılan olarak hedefleri sistem getaddrinfo'su üzerinden çözer — yolda sahtelenen DNS yanıtları bağlantı hedefinin seçimini etkiler. P11, hedef çözümlemesini çekirdek içinde DoH'ya (RFC 8484) taşır: DNS sunucusuna giden trafik bir ana makineye giden TLS'den ayırt edilemez ve bayrak çözümlemeyi bozamaz.

| Yama | Yapılan |
|------|-------------|
| P11/1 | DoH TLS istemcisi için mbedTLS 3.6.8 alt kümesinin gömülmesi |
| P11/2 | `--doh <url>`: desync mekanizmasını atlayan plain TLS üzerinde RFC 8484 POST; önbellek — yanıttan TTL (600 s ile sınırlı), 64 kayıt; zorunlu sertifika doğrulaması: 9 gömülü kök + sistem deposu, güvensiz mod yok; önce A sorgusu, NODATA'da tek AAAA yeniden denemesi; herhangi bir başarısızlık → getaddrinfo'ya fallback (deneme başına ~3 s) |
| P11/3 | Uygulama anahtarı (varsayılan OFF) + uç nokta seçimi (varsayılan `https://8.8.8.8/dns-query`; dns.google ve 1.1.1.1 ön ayarları); `--doh` yalnızca çalışan başlatmada eklenir — paklar ve geçici tanılama motorları açık komutla gider (referans bozulmaz) |
| P11/4 | X2 rapor başlığında DNS modu satırı (tekil + fullpack) |

</details>

<details>
<summary><b>P15/P16 serileri — ağ profilleri ve ağ sağlığı (4 commit, 10.12.2026)</b></summary>

| Yama | Yapılan |
|------|-------------|
| P15/1 | Profillerin çekirdeği: `filesDir/network_profiles.json` içinde ağ başına profiller (strateji kodu/kendi satırı, rotasyon havuzu, rastgeleleştirme/jitter/DoH/DNS anahtarları, otomatik seçim meta verileri: tarih, puanlar, eşik) |
| P15/2 | Otomatik seçim tamamlanınca profilin yazılması + motor başlangıcında uygulanması |
| P15/3 | Ayarlarda "Ağ profilleri" ekranı: otomatik seçim meta verili kartlar, "Uygula / Geçerli ayarlardan üzerine yaz / Sil" eylemleri, geçerli ayarların profil olarak kaydedilmesi |
| P16 | Ağ sağlığı dedektörü: başlangıçtan ~4 s sonra çalışan motor üzerinden 4 alan adlı prova (testler sırasında atlanır); ≥2 başarısızlık → "DPI yeniden yapılandırıldı, otomatik seçimi çalıştırın" bandı, profil eşiğinin altında puan → bayat profil ipucu; sessizlik sağlıklı anlamına gelir; talep üzerine prova için menü öğesi |

</details>

<details>
<summary><b>D2 serisi — coğrafi konum olmadan ağ kimliklendirme (5 commit, 12–13.12.2026)</b></summary>

| Yama | Yapılan |
|------|-------------|
| D2/1 | Herhangi bir koşu kaynağı için otomatik seçim tamamlama kontürü — "Kendi listeniz" ile tam döngü artık kaybolmuyor: profil → durum → VPN |
| D2/2 | Coğrafi konum olmadan kimliklendirme: `ACCESS_FINE_LOCATION` manifest'ten sonsuza dek kaldırıldı; Android 13+ — "Yakındaki cihazlar" (neverForLocation) ile SSID, Android 9–12 — izinsiz ağ parmak izi (DhcpInfo'dan ağ geçidi/önek/DNS, `net:<gw>/<önek>:<dns>` anahtarı); manuel ağ adları; tanımlayıcı her motor başlangıcında ve Wi-Fi değişiminde kaydedilir — "asla koşu bekleme" |
| D2/3 | Ana pencerede profil satırı ("Bağlandı - profil …", dokunuş profilleri açar); NetworkCallback ile Wi-Fi değişim takibi — profil uygulama yeniden açılmadan güncellenir; uygulama başlangıcında depolama kendi kendine kontrolü + X2 raporu ortamında satır |
| D2/4 | Yeni şema için profiller ekranı: açıklamalı Nearby isteği, yalnızca ekranda ve bir kez; parmak izi yolu hiçbir izne ihtiyaç duymaz; kimliklendirme yöntemi satırı, ağları yeniden adlandırma, aynı yönlendirici riski ipucu |
| D2-fix1 | Sessiz otomatik seçim uygulaması, zaten bir profil tarafından uygulanmış argümanları tanır |

</details>

<details>
<summary><b>D3/D4 serileri — S paketi ve ağ sağlığı v2 (9 commit, 14–18.12.2026)</b></summary>

| Yama | Yapılan |
|------|-------------|
| D3 | Standart S paketi (22 strateji, №1..№22) pak-30'nun yerini alır: otomatik seçimi, rotasyonu ve UI etiketlerini yönetir; eski 30'luk paket (A1..C10) yalnızca tanılamada (tam X2 + tekil test) ve eski profillerin okunmasında kalır; otomatik seçim kaynak diyaloğu (kendi/standart) — seçim listeyi etkinleştirir; birleşik strateji etiketi ("Standart liste: №N" / "Kendi listeniz: …") ana pencerede ve ayar özetinde |
| D4/1 | Ağ sağlığı v2: 6 ağırlıklı alan adı + RTT + yeniden deneme, BLOCKED/STALE kararları, ağ profilinde RTT baz çizgisi ve prova önbellek düğümleri |
| D4/2 | Koşu hijyeni: koşu stratejileri arasında rastgele 3–10 s duraklamalar (varsayılan ON), onaylı saatte 1500 bağlantı koşu bütçesi |
| D4/3 | Tam kapsamlı DNS etiketleri: X2 başlıklarında/profillerde/dışa aktarmada private-DNS modu, profillerde/dışa aktarmada/otomatik seçim durumunda fake-SNI, içe aktarım her iki formatı da okur |
| D4fix/1 | Profil ağı takip eder: args-sahibi takibi, Wi-Fi değişiminde yabancı argümanlar bu ağın profiliyle değiştirilir |
| D4fix/2 | Koşu kazananı her zaman uygulanır ("sonra uygula" yok); mevcut bir ağın profili yinelemesiz güncellenir |
| D4fix/3 | Sağlık bandı yalnızca motor başlangıcından sonraki bir dakika içinde gösterilir (prova başına titreme yok); işaret-feneri karşıtı prova politikası |
| D4fix/4 | Otomatik RTT provasının yerine pasif trafik izleyici (kullanıcı kararı): 1 Hz çekirdek sayaçları, sıfır giden paket — işaret feneri olamaz; DROP (baz çizginin %40'ının altında 15 s kalıcı düşüş) ve STALL (talep canlıyken trafiğin durması) bantları, birleşik kayan-10 sn metriği, kümülatif sessiz bildirim |
| D4fix/5 | "Ağ sağlığını kontrol et" menü öğesi son 10 aktif dakikanın pasif gelen hızı medyanını gösterir |

</details>

<details>
<summary><b>D-5 serisi — "Seçim modları" ve ağ profillerinin dışa/içe aktarılması (12 commit, 19–23.12.2026)</b></summary>

| Yama | Yapılan |
|------|-------------|
| D-5/1 | Ana penceredeki "Düzenleyici" düğmesi "Seçim modları" merkezi olur: Standart liste (geçerli ağ için S paketi puanları, en iyi üstte, geçerli olan işaretli, dokunuş → onay → otomatik seçimle aynı kontürle uygulama), Tanı listesi (tamamlanan son tam X2 koşusunun A1..C10 puanları, yalnızca görüntüleme), komut satırı düzenleyici girişi; D-5/1fix — RTT baz çizgi provası artık motorla çarpışmıyor; D-5/1fix2 — koşu sonrası motorun otomatik başlatması artık ekran kilidiyle engellenmiyor |
| D-5/2 | "Kendi listeniz": kullanıcı stratejileri deposu (satır doğrulaması, yinelemelerin ayıklanması, açma/kapama anahtarları, koşu sırasında `{sni}` değişimi); tam başarısızlık diyaloğu "En iyi strateji X olasılıktan N puan aldı" (yalnızca ekrandan başlatılan koşular için, sessiz yollar bozulmaz); D-5/2fix1 — silme, kaprisli uzun basma yerine açık bir onay kutusu silme moduna dönüştürüldü |
| D-5/3 | "Deneysel testler": kendi stratejileri için laboratuvar — tekil/çoklu koşu modu, canlı göstergeli kayıt tabanlı seçenekler kartı (DoH, duraklamalar, rastgeleleştirme, çekirdek jitter'ı), "Kendi listenize ekle" onay kutulu sonuç tablosu, en iyi sonucun vurgulanması; D-5/3fix1 — küme yalnızca kendi stratejileri (paket tamamen kaldırıldı) + kendi satırları için açık silme modu; D-5/3fix2 — laboratuvar seçenekleri laboratuvara özgü: koşu stratejileri olduğu gibi test eder, global anahtarlar ve kullanıcının motoru ne okunur ne yazılır; D-5/3fix3 — motor çalışırken başlatma engellenir + tam sayfa kaydırma |
| D-5/4 | Ağ profillerinin dışa/içe aktarılması: aynı json kapsayıcısında `profiles` bölümü (2.1.0/2010 formatı), çakışma diyaloglarıyla içe aktarma, sıkı parmak izi doğrulamalı yeni ağ diyaloğunda "İçe aktar", toplu içe aktarma, yalnızca Standart listenin maskelenmesi; D-5/4fix1 — doğrudan "Ağ profilleri" ekranından dışa aktarma: karttaki düğme, "⋮ → Profilleri dışa aktar" (çoklu seçim), "Dosyaya kaydet…", "Paylaş…" (FileProvider → Telegram "Kaydedilen mesajlar"), 2 sıra düğmeli kart; D-5/4fix2 — varsayılan dosya adı = profil adları (`Asus-12_Tp-Link_45.json`): öneksiz, dosya sistemine uygun temizleme (geçersiz karakterler → "_", Windows rezerve adları, sondaki noktalar), tüm ad sınırında 250 baytlık UTF-8 sınırı, Kiril/emoji asla kesilmez |

</details>

## Bağımlılıklar

* [ByeDPI](https://github.com/hufrea/byedpi) — bypass motoru
* [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)
* [mbedTLS](https://github.com/Mbed-TLS/mbedtls) (gömülü 3.6.8 alt kümesi) — çekirdek DoH çözümleyicisinin TLS istemcisi

## Teşekkürler

* [hufrea](https://github.com/hufrea) — [ByeDPI](https://github.com/hufrea/byedpi) için
* [romanvht](https://github.com/romanvht) — bu fork'un temeli olan [ByeByeDPI](https://github.com/romanvht/ByeByeDPI) için
* [dovecoteescapee](https://github.com/dovecoteescapee) — ilk [ByeDPIAndroid](https://github.com/dovecoteescapee/ByeDPIAndroid) uygulaması için

## Lisans

[GNU GPL-3.0](LICENSE) — temel projede olduğu gibi.
