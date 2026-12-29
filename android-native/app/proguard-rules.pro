# Android 组件由 Manifest 生成的规则保留；Media3、Compose、Coil 和协程
# 使用各依赖附带的 consumer rules，不再整包禁止裁剪和优化。

# Rust 导出函数按类名和 native 方法名绑定，只保留实际 JNI 边界。
-keep,allowoptimization class app.pipo.nativeapp.data.JsonRustPipoBridge {
    native <methods>;
}
-keep,allowoptimization class app.pipo.nativeapp.data.studio.local.LocalStudioNative {
    native <methods>;
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# 播放通知通过 Class.forName 创建 Activity Intent。
-keepnames class app.pipo.nativeapp.MainActivity

# 保留诊断堆栈和运行时注解所需信息，业务方法仍可优化。
-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod, SourceFile, LineNumberTable

# 诊断日志里记的是异常类的 simpleName；混淆后会变成 "u" 这种没法诊断的名字（2026-10-28 晨 dj_station_brief errorType=u）。
-keepnames class ** extends java.lang.Throwable

# ONNX Runtime 的 JNI 用 FindClass/GetMethodID 反向引用 ai.onnxruntime.* 类与构造器，混淆会导致运行期 NoClassDefFoundError。
-keep class ai.onnxruntime.** { *; }
