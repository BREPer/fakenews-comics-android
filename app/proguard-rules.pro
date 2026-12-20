# R8 规则集中在这里；Hilt / OkHttp / Coil / security-crypto 自带 consumer rules，不用重复抄。

# 注解与泛型签名是 Retrofit 的调用契约，R8 默认会精简掉
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations

# ---- kotlinx.serialization ----
# 插件生成的 $serializer / Companion 是合成类，没有直接引用，不 keep 会被当死代码删除
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    public static <1>$$serializer INSTANCE;
}

# ---- Retrofit ----
# 服务接口只被动态代理调用，代码里没有直接引用；不 keep 整段会被裁掉
-keep,allowobfuscation interface com.fakenews.comics.data.net.FakenewsApi
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

# 响应 DTO 必须整包 keep：只出现在 `Response<ApiEnvelope<T>>` 类型参数里的 DTO（例如
# LoginResultDto、AuthEnabledDto）代码里没有直接引用，R8 会把它们当死代码删掉，
# 方法泛型签名随之退化成 `ApiEnvelope<Object>`，运行时 Retrofit 创建 converter 直接抛
# `Unable to create converter for ApiEnvelope<java.lang.Object>`（vc10 在模拟器上实测到：
# 登录错误密码的 401 路径一触发就报错）。DTO 本身也靠反射/serializer 反序列化，一并保留。
-keep class com.fakenews.comics.data.model.** { *; }

# security-crypto 依赖的 Tink 只在类注解里引用 errorprone，运行时不需要这个类
-dontwarn com.google.errorprone.annotations.Immutable
