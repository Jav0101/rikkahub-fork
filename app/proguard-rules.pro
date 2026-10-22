# ONNX Runtime（com.microsoft.onnxruntime:onnxruntime-android:1.22.0）的 JNI 层用
# FindClass / GetMethodID / GetFieldID 按「类名 + 签名」反射查找 Java 侧成员，而 1.22.0 的
# AAR 顶层只有 AndroidManifest.xml + R.txt + classes.jar，没有自带 consumer ProGuard 规则。
#
# 典型受害者：ai.onnxruntime.TensorInfo 的构造器 TensorInfo(long[], OnnxJavaType, OnnxTensorType)
# 是 package-private，且只被 native 调用（Java 侧无人 new）→ R8 判定为死代码删除 →
# sess.run() 在 native 侧直接 abort：
#
#   JNI DETECTED ERROR IN APPLICATION: mid == null
#       in call to NewObject
#       from boolean[] ai.onnxruntime.OrtSession.run(long, long, long, java.lang.String[],
#             long[], long, java.lang.String[], long, ai.onnxruntime.OnnxValue[], long[], long)
#     #06 convertToTensorInfo+664                libonnxruntime4j_jni.so
#
# 注意：R8 删除成员不会写进 mapping.txt，所以「mapping.txt 里 ai.onnxruntime.* 类名都在」
# 并不能证明 R8 是安全的——只有 native 调用链能暴露这类问题。
#
# 这类崩溃是 SIGABRT（native 信号），绕开 JVM 的 UncaughtExceptionHandler，
# catch (e: Exception) 也兜不住，因此必须靠 keep 规则从源头避免。

-keep class ai.onnxruntime.** { *; }
