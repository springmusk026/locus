plugins {
    alias(libs.plugins.locus.jvm.library)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(projects.core.agent)
    // api: SshService.withClient hands out sshlib's client. sshlib depends on JVM Tink; the app already ships
    // tink-android (same version, same API). Its R8 rules are in src/main/resources/META-INF/proguard.
    api(libs.sshlib) { exclude(group = "com.google.crypto.tink", module = "tink") }
    runtimeOnly(libs.tink.android)
}
