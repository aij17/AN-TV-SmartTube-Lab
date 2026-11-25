# AN TV · SmartTube Music Lab

تجربة مستقلة لإزالة الموسيقى من الصوت داخل مشغّل SmartTube. **ليست إصدار AN TV الرسمي، ولم تعتمد على التلفزيون الفعلي بعد.** إنتاج AN TV 1.3.58 لا يتغير.

## الحالة

- بُنيت نسخة `com.antv.smarttube.lab` بمفتاح debug مستقل، باسم «SmartTube · AN تجربة».
- معالجة MRX محلية داخل مسار PCM، بدون التقاط صوت النظام أو كتمه.
- خيار التجربة معطّل افتراضيًا. من إعدادات المشغل: «AN TV · تجربة إزالة الموسيقى». أعد فتح الفيديو بعد التغيير.
- نوافذ 3 ثوانٍ بتداخل 1.5 ثانية، وذاكرة انتظار محدودة. عند خطأ قابل للاسترداد يبقى الصوت الأصلي وتظهر رسالة.
- تزال الموسيقى المقدّرة من الأصل، بدل الاكتفاء بمسار الكلام الذي قد يحذف المؤثرات.
- اجتاز اختبار تدفق PCM على محاكي ARM64: نفس عدد عينات الإدخال والإخراج. سرعة المحاكي لا تمثل سرعة التلفزيون.
- لا يوجد ضمان إزالة كاملة أو حفظ كل صوت. الغناء والكلام المتداخل والموسيقى الشبيهة بالصوت البشري تحتاج تقييمًا سمعيًا.
- اختبار مزامنة الفيديو والتشغيل المتواصل وموارد ARM32 ما زال مطلوبًا قبل الاعتماد.

## البناء

```sh
git clone --recurse-submodules https://github.com/aij17/AN-TV-SmartTube-Lab.git
cd AN-TV-SmartTube-Lab
./gradlew :smarttubetv:assembleStbetaDebug --no-daemon --max-workers=2
```

يتطلب JDK 17 وAndroid SDK. النموذج وONNX Runtime مضمّنان للبناء. لا تستخدم مفاتيح توقيع AN TV. محدث SmartTube التلقائي معطّل لهذه الحزمة، وتهيئة Firebase الأصلية لا تعمل افتراضيًا. GitHub Actions معطّل للمستودع التجريبي.

## المصادر والتراخيص

- SmartTube عند `b6a1c8221fa395f91786d29202454b864df2a91e`: https://github.com/yuliskov/SmartTube (MIT).
- ExoPlayer المضمّن: Apache-2.0، إشعاراته محفوظة.
- MRX: https://github.com/merlresearch/cocktail-fork-separation (MIT)، تحويل ONNX: https://huggingface.co/audiojs/mrx.
- ONNX Runtime Android 1.22.0: MIT.
- توثيق SmartTube الأصلي: [README.upstream.md](antv-lab/README.upstream.md).

تفاصيل الاختبارات والمصادر في `antv-lab/`. لا ينشر هذا المستودع تحديثًا لتطبيقات المستخدمين.
