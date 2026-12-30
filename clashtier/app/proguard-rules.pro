# R8 保留规则（1.0.1 起 release 开启 minify）
#
# JNI 侧按「类名 + 方法名」查找的对象：native 方法名必须与 jni_bridge.cpp / zt_bridge.cpp 中的
# Java_io_clashtier_app_core_* 符号一致；ZeroTierEventSink.onZtEvent() 由 C++ 通过
# GetMethodID("onZtEvent", "()V") 回调，重命名/内联都会导致回调丢失（表现为状态永不刷新）。
-keep class io.clashtier.app.core.MihomoCore { *; }
-keep class io.clashtier.app.core.ZeroTierNative { *; }
-keep class io.clashtier.app.core.ZeroTierEventSink {
    public void onZtEvent();
}

# 所有 native 方法及其所属类名、方法名保留
-keepclasseswithmembernames class * {
    native <methods>;
}

# 保留枚举 values()/valueOf()（配置 JSON 里按名字读写枚举）
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
