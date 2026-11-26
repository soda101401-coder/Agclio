plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.wire)
}

android {
    namespace = "ai.antigem.protocol.agy.proto"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        minSdk = 37
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    jvmToolchain(21)
}

wire {
    sourcePath {
        srcDir("src/main/proto")
    }
    kotlin {
        rpcRole = "client"
        rpcCallStyle = "suspending"
    }
}

dependencies {
    api(libs.wire.runtime)
    api(libs.wire.grpc.client)
    testImplementation(libs.junit)
}
