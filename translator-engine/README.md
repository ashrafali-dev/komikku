# মাংগা ট্রান্সলেটর — পাইপলাইন মডিউল

বাবল ধরা → OCR → লাইন-নম্বরসহ `[001]` মার্কার দিয়ে চ্যাটবট ওয়েবসাইটে পাঠানো →
অনুবাদ ফিরিয়ে পরিষ্কার করা বাবলের জায়গায় বসানো।

অ্যাপের খোলস (হাফ/ফুল ভিউ, Google লগইন, সেটিংস) এই মডিউলের বাইরে;
খোলস শুধু `MangaPipeline` ফ্যাসাদের সঙ্গে কথা বলে। ডিটেকশন ও OCR
ইন্টারফেসের (`TextDetector`, `OcrReader`) আড়ালে — ডিফল্ট ONNX বাস্তবায়নের
বদলে ওপেনসোর্স-ভিত্তির ইঞ্জিন বসালে মার্কার/ক্লিনার/প্লেসমেন্ট/চ্যাটবট ধাপ
অপরিবর্তিত থাকবে।

## ফাইল

`src/main/kotlin/com/mangatranslator/pipeline/`

| ফাইল | কাজ |
|---|---|
| `Types.kt` | `BoxF`, `Detection`, `Region`, `Lang` (বিশুদ্ধ) |
| `ModelStore.kt` | মডেল তালিকা, ডাউনলোড-অন-ডিমান্ড, SHA-256 যাচাই; APK-তে মডেল নেই |
| `BubbleDetector.kt` | `TextDetector` ইন্টারফেস + `OnnxBubbleDetector` (ogkalu RT-DETR-v2 int8) |
| `DetectorLogic.kt` | NMS, টেক্সট-বাবল জোড়া, ডুপ্লিকেট বাদ, পড়ার ক্রম (বিশুদ্ধ) |
| `OcrEngine.kt` | `OcrReader` ইন্টারফেস + `PpOcrEngine` (PP-OCRv6 det+rec zh/en, PP-OCRv5 korean rec) |
| `CharSpotOcr.kt` | জাপানি OCR: CharSpot small (97.8% যাচাই করা) + `LangOcrRouter` (ja=CharSpot, ko=PP-OCRv5, zh/en=PP-OCRv6) |
| `CharSpotPrep.kt` | CharSpot স্কেল/গ্রিড/vocab-ডিকোড গণিত (বিশুদ্ধ) |
| `OcrPrep.kt` | ক্রপ মার্জিন ১২%, alpha flatten, সাদা বর্ডার, জাপানি উল্লম্ব CCW ঘোরানো, CTC ডিকোড (বিশুদ্ধ) |
| `MarkerCodec.kt` | `[NNN]` বানানো/পার্স; ২ অক্ষরের উত্তরও সম্পূর্ণ ধরা, কোনো ন্যূনতম দৈর্ঘ্য নেই (বিশুদ্ধ) |
| `BubbleCleaner.kt` | বাবলের ভিতরের রঙ (mode) দিয়ে শুধু লেখার মাস্কে ভরাট; সাদা বাবল কালো হওয়া কাঠামোগতভাবে অসম্ভব (বিশুদ্ধ পিক্সেল যুক্তি) |
| `Placement.kt` | নিরাপদ আয়তক্ষেত্র (১০% ইনসেট, টেক্সট বাক্সের চেয়ে ছোট নয়), ফন্ট ফিট বাইনারি সার্চ (বিশুদ্ধ) |
| `AndroidAdapters.kt` | Bitmap ক্লিনার + StaticLayout দিয়ে বাংলা আকারসহ আঁকা (haloসহ) |
| `ChatbotBridge.kt` | WebView JS: ইনপুটে লেখা বসিয়ে যাচাই, Send একবারই (টোকেন গার্ড, ডবল-সেন্ড নয়), সম্পূর্ণ = শেষ মার্কার + লেখা স্থির + streaming নয় (বিশুদ্ধ) |
| `MangaPipeline.kt` | ফ্যাসাদ: `processPage` → `buildPrompt` → `applyReply` |

`src/main/assets/pipeline/` — OCR charset (`ppocr_v6_dict.txt`,
`ppocr_v5_korean_dict.txt`)।

`src/test/kotlin/.../` — JVM ইউনিট টেস্ট: MarkerCodec, Placement গণিত,
BubbleCleaner রঙ যুক্তি, ChatbotBridge সম্পূর্ণতা/গার্ড, OcrPrep, DetectorLogic।

## আচরণের মূল নিয়ম

- **মার্কার N = বাবল N-1 সবসময়।** খালি OCR বাবলও মার্কার পায়, নম্বর সরে না।
  ডুপ্লিকেট/রেঞ্জের বাইরের মার্কার আলাদাভাবে বাদ, বাকিগুলো বসে; অনুমান করে
  অন্য বাবলে বসানো হয় না। মার্কারহীন উত্তর: এক বাবলে যেকোনো অ-খালি উত্তর
  (২ অক্ষরও) বসে; একাধিক বাবলে প্যারাগ্রাফ সংখ্যা হুবহু মিললেই বসে।
- **ক্লিনার:** রঙের নমুনা শুধু বাবলের ভিতর থেকে (টেক্সট বাদে), লেখা শুধু
  মাস্কের ভিতরে বদলায়, বাকি পিক্সেল হুবহু। বাবল থাকলে লেখা বাবল-উপবৃত্তের
  (ellipse, অক্ষ ৯৮.৫%) ভিতরে আটকানো — কোণে সাদা আয়তক্ষেত্র ওঠে না
  (research/e2e-proof.md)। নমুনা না পেলে ছোঁয় না।
  উজ্জ্বলতা যাচাই ব্যর্থ হলে সলিড ফিল ফলব্যাক।
- **OCR ক্রপ:** ডিটেক্টরের টেক্সট বাক্স + ১২% মার্জিন, alpha সাদার ওপর
  flatten, সাদা বর্ডার, জাপানি উল্লম্ব লেখা CCW (−৯০°) ঘোরানো।
- **চ্যাটবট:** ইনপুটে লেখা পড়ে যাচাই না হলে Send চাপে না। একই টোকেনে
  দ্বিতীয় ক্লিক পেজ-সাইডেই আটকায়। সম্পূর্ণতার শর্তে দৈর্ঘ্য নেই।
- **মডেল:** ভাষা অনুযায়ী প্যাক ডাউনলোড (ja ≈৫৫ MB CharSpotসহ, zh/en ≈৪২ MB, ko ≈৩৪ MB),
  SHA-256 মিললেই ব্যবহার। onnxruntime-android 1.21.1 পিন করা (armv7 আছে)।

## ব্যবহার

```kotlin
// একবার: ভাষার প্যাক নামানো (ব্যাকগ্রাউন্ড থ্রেডে)
ModelStore.downloadPack(context, Lang.JA) { pct -> /* progress */ }

val pipeline = MangaPipeline.createDefault(context, setOf(Lang.JA)) // ja=CharSpot
val result = pipeline.processPage(pageBitmap, Lang.JA)
val prompt = pipeline.buildPrompt(result, userInstruction)
// ChatbotBridge.jsSetInput(prompt) -> যাচাই -> jsClickSend(token)
// -> jsVerifySent() -> jsPoll(pipeline.expectedLastMarker(result))
//    + CompletionTracker দিয়ে সম্পূর্ণ ধরা
val applied = pipeline.applyReply(result, replyText, typeface)
// applied.bitmap, applied.missing (আবার চাওয়ার বাবল)
```

ওপেনসোর্স-ভিত্তির ইঞ্জিন বসাতে: `TextDetector`/`OcrReader` বাস্তবায়ন করে
`MangaPipeline(detector, ocr)`-এ দিলেই হবে।

## সৎ সীমা

- ফোনে গতি/RAM এখনো মাপা হয়নি (ডেস্কটপে ডিটেক্টর ০.৩–১.৪ সেকেন্ড/পেজ)।
- জাপানি OCR CharSpot small ৯৭.৮% অক্ষর-নির্ভুল (র ক্রপে মাপা, PP-OCRv6 ছিল ৮৯.৩%), চীনা ৯৮.৫%, কোরিয়ান ~৯৮%। armv7 ফোনে CharSpot লোড/গতি/RAM যাচাই বাকি।
- চ্যাটবট সাইটভেদে DOM আলাদা — `SiteSelectors` সাইট অনুযায়ী সাজাতে হবে;
  ডিফল্ট সিলেক্টর সাধারণ ধরনের।
- আর্টের ওপরের বড় SFX ক্লিনে হালকা দাগ থাকতে পারে (ডিফিউশন ইনপেইন্ট)।

## Komikku পোর্ট (translator-engine মডিউল)

এই মডিউল Komikku ফর্কের ভেতরে `translator-engine/` হিসেবে বসানো; package
নাম আগেরই (`com.mangatranslator.pipeline`)। SDK/Kotlin/JVM স্তর Komikku-র
convention plugin থেকে আসে (minSdk 26, compileSdk 37.2, JVM 17, Kotlin 2.4);
onnxruntime-android 1.21.1 পিন করা (armv7 আছে, AAR যাচাই করা)।

ক্রাশ-ফিক্স স্তর (নতুন ফাইল): `EngineLog.kt` — ফাইলে ধাপে ধাপে লগ
(MODEL/EXTRACT/CLEAN/SEND/RECEIVE/PLACE, সংখ্যাসহ, `copyableLog()` দিয়ে কপি)
আর ব্রেডক্রাম্ব মার্কার (অ্যাপ মরলেও থাকে); `ModelSessions.kt` — একবারে এক
মডেল লোড (লক), lazy লোড (pipeline বানালে কিছুই লোড হয় না), ফলব্যাকে পুরনো
মডেল বন্ধ করে নতুন, ক্র্যাশ-লুপ ব্রেকার (লোডে মরলে পরেরবার light plan:
1 thread, basic opt, arena/memory-pattern বন্ধ; জাপানিতে PP-OCR প্যাক থাকলে
সেটাই)। ব্যবহার আগের মতোই `MangaPipeline.createDefault(...)`; শেল SEND/
RECEIVE-এর আসল মুহূর্তে `logSend`/`logReceive` ডাকবে।
