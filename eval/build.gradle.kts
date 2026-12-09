plugins { kotlin("jvm"); application }
kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
tasks.withType<JavaCompile>().configureEach { sourceCompatibility = "17"; targetCompatibility = "17" }
application { mainClass.set("org.localcaptions.eval.MainKt") }
tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir }
dependencies {
    implementation(project(":asr"))
    runtimeOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")
    runtimeOnly("org.json:json:20240303")
}
