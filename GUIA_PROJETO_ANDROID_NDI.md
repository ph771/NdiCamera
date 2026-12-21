# Guia Completo do Projeto: App Android Câmera NDI (Vídeo + Áudio + Tally + Lentes + Zoom & Foco)

Todos os arquivos de código do aplicativo estão prontos e incluem suporte a **Vídeo NV12 (720p/1080p)**, **Áudio PCM 48 kHz em tempo real**, **Troca de Lente (Frontal/Traseira)**, **Luz de Tally (Program/Preview)**, **Zoom por Pinça (Pinch-to-Zoom)** e **Foco por Toque (Tap-to-Focus com trava AF/AE Lock)**.

## 1. Mapa de Arquivos do Projeto no Android Studio

Ao criar um projeto **Native C++** no Android Studio com o pacote `com.example.ndicamera`, posicione os arquivos nos seguintes caminhos:

| Arquivo | Caminho no Projeto Android Studio | Função Principal |
| :--- | :--- | :--- |
| `ndi_bridge.cpp` | `app/src/main/cpp/ndi_bridge.cpp` | Ponte JNI C++: envia vídeo (`NV12`), converte e envia áudio (`Float32` 48 kHz) e consulta Tally/Conexões |
| `CMakeLists.txt` | `app/src/main/cpp/CMakeLists.txt` | Compila a ponte C++17 com otimização `-O3` e vincula ao `libndi.so` |
| `MainActivity.kt` | `app/src/main/java/com/example/ndicamera/MainActivity.kt` | Controle de CameraX, gestos de Zoom/Foco, captura `AudioRecord`, troca de lente/resolução e Tally |
| `activity_main.xml` | `app/src/main/res/layout/activity_main.xml` | Interface em modo paisagem com visor, anel de foco, indicador de zoom, moldura de Tally e botões |
| `AndroidManifest.xml` | `app/src/main/AndroidManifest.xml` | Permissões de Câmera, Microfone (`RECORD_AUDIO`) e descoberta mDNS (`CHANGE_WIFI_MULTICAST_STATE`) |
| Headers NDI SDK (`.h`) | `app/src/main/cpp/include/` | Copie os arquivos da pasta `include/` do NDI SDK for Android (`Processing.NDI.Lib.h`, etc.) |
| `libndi.so` | `app/src/main/jniLibs/arm64-v8a/libndi.so` | Copie a biblioteca de 64 bits da pasta `lib/arm64-v8a/` do NDI SDK for Android |

## 2. Configuração do `app/build.gradle.kts`

Substitua o bloco `android` e `dependencies` do arquivo `app/build.gradle.kts` pela configuração abaixo:

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.ndicamera"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.ndicamera"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17 -O3"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    val cameraxVersion = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
}
```

## 3. Como Funcionam os Gestos de Zoom e Foco e os Recursos NDI

* **Zoom por Pinça (`ScaleGestureDetector` + `setZoomRatio`):** Faça o gesto de pinça com dois dedos em qualquer lugar do visor para ajustar o zoom óptico/digital continuamente entre o mínimo e o máximo suportados pela lente. O indicador `Zoom: X.Xx` no topo mostra o nível exato, e um toque simples sobre esse indicador reseta o zoom para `1.0x`.
* **Foco por Toque e Trava AF/AE (`FocusMeteringAction`):** Um **toque simples** em qualquer ponto da imagem exibe um anel amarelo e ajusta o foco (`FLAG_AF`) e a fotometria/exposição (`FLAG_AE`) naquele objeto (voltando ao foco contínuo após 5 segundos). Já um **toque longo (segurar o dedo)** ativa o **AF/AE Lock** (`disableAutoCancel()`), deixando o anel laranja fixo para que a câmera não mude o foco nem a exposição durante a transmissão até você tocar novamente na tela.
* **Áudio do Microfone (`NDIlib_audio_frame_v2_t`):** Captura áudio em 48.000 Hz (`CAMCORDER`), converte de PCM 16-bit para Float32 planar em C++ e envia junto ao vídeo, com botão de Mute instantâneo.
* **Luz de Tally (`NDIlib_tally_t`):** Acende a moldura da tela em **vermelho (`PGM - NO AR`)** quando a câmera está cortada no ar ou **verde (`PVW - PREVIEW`)** quando está selecionada no Preview do OBS Studio / vMix.

## 4. Código do `app/src/main/AndroidManifest.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.example.ndicamera">

    <!-- Permissões de Câmera, Microfone e Rede Multicast (mDNS NDI) -->
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />

    <uses-feature android:name="android.hardware.camera.any" />

    <application
        android:allowBackup="true"
        android:label="NDI Camera"
        android:supportsRtl="true"
        android:theme="@style/Theme.AppCompat.DayNight.NoActionBar">
        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:configChanges="orientation|screenSize|keyboardHidden"
            android:screenOrientation="landscape">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
```

## 5. Código do Layout `app/src/main/res/layout/activity_main.xml`

```xml
<?xml version="1.0" encoding="utf-8"?>
<FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:background="#000000">

    <!-- Visor da Câmera em Tela Cheia -->
    <androidx.camera.view.PreviewView
        android:id="@+id/previewView"
        android:layout_width="match_parent"
        android:layout_height="match_parent" />

    <!-- Anel Visual de Foco (Amarelo = Foco no Ponto / Laranja = AF/AE Travado) -->
    <View
        android:id="@+id/focusRingView"
        android:layout_width="72dp"
        android:layout_height="72dp"
        android:clickable="false"
        android:focusable="false"
        android:visibility="gone" />

    <!-- Moldura de Luz de Tally (Vermelho = Program / Verde = Preview) -->
    <View
        android:id="@+id/tallyBorderView"
        android:layout_width="match_parent"
        android:layout_height="match_parent"
        android:clickable="false"
        android:focusable="false" />

    <!-- Barra Superior: Status NDI + Indicador PGM/PVW + Badge de Zoom -->
    <LinearLayout
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_gravity="top|start"
        android:layout_margin="16dp"
        android:orientation="horizontal">

        <TextView
            android:id="@+id/tvTallyBadge"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:layout_marginEnd="8dp"
            android:background="#E53935"
            android:paddingHorizontal="10dp"
            android:paddingVertical="6dp"
            android:text="PGM (NO AR)"
            android:textColor="#FFFFFF"
            android:textStyle="bold"
            android:visibility="gone" />

        <TextView
            android:id="@+id/tvStatus"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:layout_marginEnd="8dp"
            android:background="#99000000"
            android:paddingHorizontal="12dp"
            android:paddingVertical="6dp"
            android:text="NDI Parado"
            android:textColor="#FFFFFF"
            android:textSize="14sp" />

        <TextView
            android:id="@+id/tvZoomBadge"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:background="#99212121"
            android:paddingHorizontal="12dp"
            android:paddingVertical="6dp"
            android:text="Zoom: 1.0x"
            android:textColor="#FFD600"
            android:textSize="14sp"
            android:textStyle="bold" />
    </LinearLayout>

    <!-- Barra Inferior: Botões de Controle (Lente, Resolução, Microfone e Iniciar/Parar NDI) -->
    <LinearLayout
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_gravity="bottom|end"
        android:layout_margin="20dp"
        android:orientation="horizontal">

        <Button
            android:id="@+id/btnSwitchCamera"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:layout_marginEnd="8dp"
            android:text="Lente: Traseira" />

        <Button
            android:id="@+id/btnToggleResolution"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:layout_marginEnd="8dp"
            android:text="Res: 720p" />

        <Button
            android:id="@+id/btnToggleMic"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:layout_marginEnd="8dp"
            android:text="Mic: Ativo" />

        <Button
            android:id="@+id/btnToggleStream"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:text="Iniciar NDI" />
    </LinearLayout>

</FrameLayout>
```
