# ===== HyperBar (LSPosed 模块) ProGuard 规则 =====

# 1) Xposed 入口：由 assets/xposed_init 里的字符串反射加载，类名和构造必须保留
-keep class btm.m.hyperstatus.MainHook { *; }
-keep class btm.m.hyperstatus.Hook { *; }

# 2) 模块自身其它类：Activity 由系统实例化，其余被上面的类引用
-keep class btm.m.hyperstatus.MainActivity { *; }
-keep class btm.m.hyperstatus.PillFeatureActivity { *; }

# 3) 激活状态握手：Hook 在 SystemUI 里按类名直接调用，混淆后就断了
-keep class btm.m.hyperstatus.HookStatus { *; }

# 4) Xposed API（compileOnly，但运行期在 SystemUI 里由 LSPosed 提供）
-keep class de.robv.android.xposed.** { *; }
-dontwarn de.robv.android.xposed.**

# 5) 保留注解与泛型签名（Compose / Miuix 反射读取需要）
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# 6) Kotlin 元数据（Compose 编译器产物需要）
-keep class kotlin.Metadata { *; }
-dontwarn kotlin.**

# 7) Compose / Miuix 官方 consumer rules 已随 AAR 提供，无需重复声明
