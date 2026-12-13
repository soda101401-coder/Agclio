plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.wire)
}

android {
    namespace = "ai.antigem.protocol.agy.proto"
    // No module resources or resource-dependent host tests.
    androidResources.enable = false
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
