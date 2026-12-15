plugins { kotlin("jvm"); application }
kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
tasks.withType<JavaCompile>().configureEach { sourceCompatibility = "17"; targetCompatibility = "17" }
application { mainClass.set("org.localcaptions.eval.MainKt") }
tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }
val speaker by sourceSets.creating
val nemotron by sourceSets.creating
kotlin.sourceSets.named("nemotron") {
    kotlin.srcDir(rootProject.file("app/src/main/java/org/localcaptions/ml/nemotron"))
    kotlin.exclude("**/LiteRtEngine.kt")
}
tasks.register<JavaExec>("nemotronEval") {
    classpath = nemotron.runtimeClasspath
    mainClass.set("org.localcaptions.eval.NemotronEvalKt")
    workingDir = rootProject.projectDir
}
kotlin.sourceSets.named("speaker") {
    // FULL host evaluation: the app's Nemotron frontend and cache; graphs run in tools/speaker_eval.py.
    kotlin.srcDir(rootProject.file("app/src/main/java/org/localcaptions/ml/nemotron"))
    kotlin.exclude("**/LiteRtEngine.kt")
}
dependencies {
    add(speaker.implementationConfigurationName, project(":asr"))
    add(speaker.implementationConfigurationName, project(":core"))
    add(speaker.runtimeOnlyConfigurationName, "org.json:json:20240303")
    add(speaker.implementationConfigurationName, "com.microsoft.onnxruntime:onnxruntime:1.32.0")
    add(speaker.implementationConfigurationName, files(rootProject.file("eval-data/speaker/sherpa-jvm.jar")))
    add(speaker.runtimeOnlyConfigurationName, files(rootProject.file("eval-data/speaker/sherpa-native.jar")))
    implementation(project(":asr"))
    runtimeOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    runtimeOnly("org.json:json:20240303")
}
tasks.register<JavaExec>("speakerEval") {
    classpath = speaker.runtimeClasspath
    mainClass.set("org.localcaptions.eval.SpeakerEvalKt")
    args(providers.gradleProperty("speakerArgs").orElse("campplus,tuning").get().split(','))
    workingDir = rootProject.projectDir
}
