plugins { id("com.android.application"); kotlin("android"); id("org.jetbrains.kotlin.plugin.compose"); id("com.google.devtools.ksp") }
// Models are bundled offline, including on the transitive litert-gpu → litert path.
configurations.configureEach { exclude(group = "com.google.android.play", module = "ai-delivery") }
val soc = providers.gradleProperty("soc").orElse("universal").get()
val htpVersions = mapOf("sm8550" to 73, "sm8650" to 75, "sm8750" to 79, "sm8850" to 81)
val aot = soc in htpVersions
val g2Redim = providers.gradleProperty("g2Redim").orNull == "true"
require(aot || soc == "universal") { "Unknown -Psoc=$soc" }
android {
    namespace = "org.localcaptions"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.localcaptions"
        minSdk = 34
        targetSdk = 35
        versionCode = 1
        buildConfigField("boolean", "G2_REDIM", g2Redim.toString())
        versionName = "0.1.0"
        buildConfigField("String", "HTP_SOC", "\"$soc\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // The upstream STATIC AAR still ships a dynamic x86 ORT. This ARM64-only app never packages it.
        jniLibs.excludes += listOf("lib/x86/**", "lib/x86_64/**", "lib/armeabi-v7a/**")
        jniLibs.useLegacyPackaging = true
        jniLibs.excludes += listOf("libQnnDsp*", "libQnnGpu", "libQnnHtpV6*", "libQnnHtpV85*").map { "**/$it.so" }
        if (aot) {
            // AOT graph only: drop the JIT compiler (plugin, HtpPrepare) and DSP libraries not used by this SoC.
            jniLibs.excludes += listOf("libLiteRtCompilerPlugin_Qualcomm", "libQnnHtpPrepare").map { "**/$it.so" }
            jniLibs.excludes += (htpVersions.values - htpVersions.getValue(soc)).map { "**/libQnnHtpV$it*.so" }
        }
    }
    sourceSets.getByName("main").assets.srcDir("../third_party/hexagon")
    if (g2Redim) {
        check(file("src/redim/assets/models/redimnet2-b3-vox2-lm.onnx").isFile) {
            "Run python3 tools/provision_models.py --g2-redim --download first"
        }
        sourceSets.getByName("main").assets.srcDir("src/redim/assets")
    }
    if (aot) {
        val assets = "src/hexagon/$soc/assets"
        check(file("$assets/models/nemotron-htp/nemotron3_diar_encoder_htp_$soc.tflite").isFile) { "Missing $soc graph: run scripts/hexagon-aot.sh" }
        sourceSets.getByName("main").assets.srcDir(assets)
    }
    androidResources { noCompress += listOf("onnx", "tflite", "litert") }
    testOptions { unitTests.isIncludeAndroidResources = true; animationsDisabled = true }
}
dependencies {
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation(project(":core"))
    implementation(project(":asr"))
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
    implementation(files("../third_party/sherpa/sherpa-onnx-static-link-onnxruntime-2.0.3.aar"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("com.google.ai.edge.litert:litert:2.4.1")
    implementation("com.google.ai.edge.litert:litert-gpu:2.4.1")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1")
    implementation("com.qualcomm.qti:qnn-runtime:2.53.0")
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    ksp("androidx.room:room-compiler:2.7.1")
    implementation("androidx.datastore:datastore-preferences:1.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    implementation(fileTree("libs") { include("*.aar", "*.jar") })
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.04.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
