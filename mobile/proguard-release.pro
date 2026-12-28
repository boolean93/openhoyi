# Release R8 rules. Manifest entry points and Android XML callbacks are
# covered by AGP's generated rules; dependency consumer rules remain enabled
# (zxing-cpp, CameraX, kotlinx-serialization, coroutines, AndroidX).
# Keep retrace source/line information and generic/annotation metadata used by
# Koog typeToken / Kotlin serialization. Do not disable optimization or obfuscation.
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations,AnnotationDefault

# SLF4J 2 loads this exact installed implementation through ServiceLoader.
# Preserve the no-op provider: losing it must not enable an alternative logger.
-keep class org.slf4j.nop.NOPServiceProvider { public <init>(); *; }

# com.android.tools.build:apksig ships no consumer rules and parses ASN.1/PKCS#7/X.509
# structures reflectively via @Asn1Class / @Asn1Field (newInstance + getDeclaredFields).
-keep class com.android.apksig.internal.asn1.** { *; }
-keep @com.android.apksig.internal.asn1.Asn1Class class * {
    public <init>();
    @com.android.apksig.internal.asn1.Asn1Field <fields>;
}

# Ktor JVM's optional IntelliJ debugger detector probes these JVM-only types.
# Inspected ktor-utils-jvm bytecode wraps the probe in catch(Throwable) and returns
# false on Android. No application/protocol path needs MXBean.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean

# Tencent Cloud RUM / TDEM SDK ships its own consumer ProGuard rules inside the AAR
# (covering JNI bridges, built-in Plugin constructors, and TDEMCore). Keep the top-level
# public entrypoints explicitly as defense-in-depth for Release R8 builds.
-keep public class com.tencent.tdem.TDEM { *; }
-keep public class com.tencent.tdem.TDEM$Companion { *; }
-keep public class com.tencent.tdem.TDEMConfiguration { public *; }
-keep public class com.tencent.tdem.TDEMConfiguration$* { public *; }

# kotlinx-serialization-core ships its own serializer/Companion consumer rules.
# App data uses explicit JSON codecs, not reflective field-name serialization.
# App tools use explicit ToolDescriptor schemas, not @Tool annotated reflection.
# No blanket app/library keep and no global dontwarn: unresolved classes fail
# the release build and must be investigated rather than suppressed.
