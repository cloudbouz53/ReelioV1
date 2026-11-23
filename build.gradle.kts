buildscript {
    configurations.classpath {
        resolutionStrategy.eachDependency {
            when (requested.group to requested.name) {
                "com.google.guava" to "guava" -> useVersion("33.7.2-jre")
                "org.apache.commons" to "commons-lang3" -> useVersion("3.18.0")
                "org.bitbucket.b_c" to "jose4j" -> useVersion("0.9.6")
                "org.bouncycastle" to "bcpkix-jdk18on" -> useVersion("1.85")
                "org.bouncycastle" to "bcprov-jdk18on" -> useVersion("1.85")
                "org.bouncycastle" to "bcutil-jdk18on" -> useVersion("1.85")
                "org.jdom" to "jdom2" -> useVersion("2.0.6.1")
            }
        }
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
}