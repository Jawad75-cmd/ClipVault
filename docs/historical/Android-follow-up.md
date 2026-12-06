> Historical development notes retained for context; these are not the current release instructions.

# ClipVault Android follow-up

عند بدء تعديل نسخة Android، راجع هذه النقاط من مراجعة Windows V2.2.6 وتحقق أولًا من السلوك المقابل في مصدر Android:

1. **الملفات الفارغة:** Windows يرسل عنصر الملف بطول صفر، لكن مستقبل Windows لا ينشئ ملف staging عندما يكون الطول صفرًا، فيُرفض الاستيراد. افحص مستقبل Android أيضًا، ثم اجعل الطرفين يحفظان ويستوردان الملف الفارغ بشكل متوافق.
2. **تحديث ملف موجود:** `ApplyPeerItem` في Windows قد يحدّث بيانات العنصر الأحدث مع الإبقاء على محتوى الملف المحلي القديم إذا كان الملف موجودًا. افحص الاستيراد في Android، ونسّق استبدال المحتوى الأقدم عند وصول إصدار أحدث للمعرّف نفسه.
3. **الحذف السحابي ومزامنة P2P:** حذف Supabase النهائي في Windows يحذف الصف المحلي دون إنشاء tombstone محلي. عند الإصلاح، إذا صار الحذف ينتقل إلى P2P، تأكد أن Android يستقبل tombstones ويطبقها، وأن الإصدارات الأقدم لا تعيد إحياء العناصر المحذوفة.

هذه تغييرات بروتوكول/تخزين مشتركة، لذا يجب اختبار Windows مع Android والإصدارات القديمة ذات الصلة بعد أي تعديل.

تبقى هذه الملاحظات خاصة بواجهة Windows ولا تتطلب بذاتها تعديل Android:
- خطأ الخاصية `HorizontalContentAlignment` في XAML داخل ZIP (النسخة المفكوكة من Windows أزالتها بالفعل).
- ثبات نسبة تقدم نافذة النقل في Windows.
- حد 300 عنصر والبحث ضمن العناصر المحمّلة؛ افحص Android مستقلًا إذا كان المطلوب تحسين سجلّه أيضًا.

Windows fixes are now implemented in the clip/ClipVault workspace copy. Windows 2.3 now adds Trusted Device Mesh V1 manifest fields and a stable device parameter to invitations. Android counterparts still need implementation and interoperability checks.


## Trusted Device Mesh — Windows 2.3

تم تنفيذ الاكتشاف والثقة التلقائية عبر أعضاء المجموعة دون موافقة إضافية على Windows. يشمل ذلك هوية ثابتة، حفظ الأجهزة، نشر إلغاء الثقة، تدوير مفاتيح الوصول، وإعادة المحاولة عند الاتصال. نسخة Android لم تُعدّل بعد.

**عند بدء تعديل Android، اقرأ أولًا:** `ClipVault/docs/ANDROID_MESH_V1.md`، وراجع `PeerSyncService.Mesh.cs` واختبارات `MeshChecks`. يوضح الملف أسماء حقول البروتوكول، حدود القوائم، قواعد الدمج، التوافق القديم، وترتيب إرسال المفتاح البديل قبل إلغاء الجلسة. لا تنس إصلاحات الملفات الفارغة واستبدال المحتوى والحذف الدائم المحفوظة أعلاه.


## منع تكرار النقل — Windows 2.9
عند تعديل Android أضف تنسيقًا بين الجلسات الصادرة والواردة لمنع نقل العنصر نفسه إلى الجهاز نفسه مرتين بالتزامن، مع تحرير الحجز عند الإلغاء أو الفشل والسماح بإعادة المحاولة. راجع PeerSyncService.TransferGuards.cs ومتطلبات Android المحدثة؛ هذه الإضافة لا تغيّر بروتوكول السلك.
