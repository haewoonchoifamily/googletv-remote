plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 릴리스 서명: CI에서 환경변수로 키스토어를 넘겨받습니다. 없으면 디버그 키로 서명합니다.
val ksFile = System.getenv("SIGNING_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }

android {
    namespace = "io.github.haewoonchoi.gtvremote"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.haewoonchoi.gtvremote"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "1.0"
    }

    signingConfigs {
        if (ksFile != null) {
            create("release") {
                storeFile = ksFile
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (ksFile != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    // 리모컨 화면은 Python 서버와 같은 web/index.html을 함께 씁니다.
    sourceSets["main"].assets.srcDirs("../../web")
    // 가족 공용 인증서(household.p12): 공개 저장소에 올리지 않고, 빌드할 때 외부 폴더에서 넣습니다.
    // 이 인증서가 들어간 앱은 한 휴대폰이 한 번 페어링하면 다른 휴대폰도 코드 없이 연결됩니다.
    System.getenv("SHARED_CERT_DIR")?.let { dir ->
        if (file("$dir/household.p12").exists()) sourceSets["main"].assets.srcDirs(dir)
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")
}
