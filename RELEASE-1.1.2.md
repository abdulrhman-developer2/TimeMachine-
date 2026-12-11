# TimeMachine 1.1.2

إصلاح جذري لتوقف التسجيل عند حد الدقيقة على HyperOS، مؤكد بتشخيص الجهاز من 1.1.1:
`recovery rotate ... SecurityException: Cannot create VirtualDisplay with non-current MediaProjection`.

- VirtualDisplay واحد فقط لكل موافقة مشاركة شاشة (Android 14+ يمنع الثاني).
- تدوير المقاطع (60 ثانية) واسترداد المشفّر بتبديل سطح المسجل على نفس
  VirtualDisplay (`setSurface` + `resize` عند تغيير الدقة)، بدون
  `setMaxDuration`/`setNextOutputFile` التي رمت الاستثناء أصلاً عند التدوير.
- إذا فشل كل تبديل: توقف نظيف، حالة صحيحة في الواجهة، تنبيه استئناف بضغطة
  بموافقة جديدة. لا تأكيد تلقائي لنافذة الموافقة أبداً.
- الواجهة تتزامن مع حالة التسجيل كل ثانيتين أثناء ظهورها.
- محلي فقط، بدون صلاحية إنترنت. يثبت فوق 1.1.1 وتبقى التسجيلات.

APK: `TimeMachine-1.1.2-release.apk`
SHA-256: `56ad0d38b8a7b89c7c1da6f0d2ea7d803013b1e1f2d334334dff3f76a1a23660`
