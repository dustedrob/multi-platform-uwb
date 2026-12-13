# Multiplatform UWB Project – Kotlin Multiplatform

This repository contains a **Kotlin Multiplatform project** for **Ultra-Wideband (UWB)** device discovery and ranging on both **Android** and **iOS** platforms. The project consists of a modular architecture with the core UWB functionality packaged as a separate library module (`uwbmodule`) and a sample application (`composeApp`) demonstrating its usage.

---

## Table of Contents

- [Overview](#overview)
- [Features](#features)
- [Architecture](#architecture)
- [Setup & Installation](#setup--installation)
- [Usage](#usage)
- [Prerequisites](#prerequisites)
- [Dependencies](#dependencies)
- [Contributing](#contributing)
- [License](#license)

---

## Overview

This project provides a **Kotlin Multiplatform** solution for **Ultra-Wideband (UWB)** device discovery and ranging. The project is structured as:

- **`uwbmodule`**: A Kotlin Multiplatform library module containing the core UWB functionality
- **`composeApp`**: A sample Compose Multiplatform application demonstrating library usage

The library combines **Bluetooth Low Energy (BLE)** for initial device discovery with **UWB** for precise distance measurement, offering a unified API across Android and iOS platforms.

### Key Concepts
- **Device Discovery**: Uses BLE advertising and scanning to find nearby UWB-capable devices
- **UWB Ranging**: Provides precise distance measurements between devices using UWB technology
- **Cross-Platform Abstraction**: Common API with platform-specific implementations for optimal hardware access
- **Reactive Architecture**: Uses Kotlin Flow for real-time device and distance updates

---

## Features

- **BLE Device Discovery**: Automatic scanning and advertising for UWB-capable devices
- **Precise UWB Ranging**: Real-time distance measurements with centimeter-level accuracy
- **Angle of Arrival**: Azimuth/elevation alongside distance, where the hardware supports it. On Android, devices with AoA-capable antennas. On iOS, only the U1 generation (iPhone 11 through 13) measures direction and reports both; iPhone 14 and later fall back to Camera Assistance (iOS 16+), which gives azimuth plus a coarse `verticalDirection` (above/below) instead of an elevation angle. Ask `capabilities()` which of the three you are on rather than guessing from the model
- **Device selection**: Narrow discovery by advertised name with `BleDiscoveryConfig.nameContains`, or list peers without ranging with them (`autoConnect = false`) and pick with `connectPeer` / `disconnectPeer`
- **Cross-Platform API**: Unified interface for both Android and iOS platforms
- **Reactive Data Flow**: Kotlin Flow-based real-time updates for device discovery and ranging
- **Permission Management**: Integrated permission handling for BLE and UWB access
- **Error Handling**: Comprehensive error reporting and recovery mechanisms

---

## Architecture

The project follows a modular architecture with the UWB functionality extracted into a separate library module:

### Project Structure

- **`uwbmodule/`**: Kotlin Multiplatform library module containing the core UWB functionality
- **`composeApp/`**: Sample Compose Multiplatform application demonstrating library usage

### UWB Module Components (`uwbmodule/`)

1. **Common Module** (`src/commonMain/kotlin/`):
   - `DeviceDiscoveryManager`: Orchestrates BLE discovery and UWB ranging
   - `MultiplatformUwb`: Main entry point and data models
   - `MultiplatformUwbManager`: Expect class for UWB operations
   - `BleManager`: Expect class for Bluetooth LE operations (moved from common project)
   - `ManagerFactory`: Factory for creating platform-specific managers

2. **Android Implementation** (`src/androidMain/kotlin/`):
   - `MultiplatformUwbManager.android.kt`: Uses androidx.core.uwb for UWB ranging
   - `BleManager.kt`: Android Bluetooth LE scanning and advertising
   - `ManagerFactory.android.kt`: Creates Android-specific manager instances

3. **iOS Implementation** (`src/iosMain/kotlin/`):
   - `MultiplatformUwbManager.ios.kt`: Uses NearbyInteraction framework for UWB
   - `BleManager.kt`: CoreBluetooth-based scanning and advertising
   - `ManagerFactory.ios.kt`: Creates iOS-specific manager instances

### Module Dependencies

The `uwbmodule` is configured as an Android library and iOS framework with the following key dependencies:
- **androidx.uwb**: Android UWB API
- **kotlinx.datetime**: Timestamp management
- **moko-permissions**: Cross-platform permission handling
- **lifecycle-viewmodel**: ViewModel support

There is no dependency injection framework: the library's managers are constructed directly, and
platform managers share state through `ManagerFactory`.

### Data Flow

1. **Discovery Phase**: BLE scanning discovers nearby devices advertising UWB service UUID
2. **Ranging Phase**: Discovered devices automatically initiate UWB ranging sessions
3. **Updates**: Real-time distance measurements flow through reactive Kotlin Flow streams
4. **Session Management**: Automatic lifecycle management for UWB sessions

### Callback Architecture

The library uses a callback-based system to bridge platform-specific implementations with common code:
- Device discovery callbacks trigger UWB session initiation
- Ranging callbacks provide real-time distance updates
- Error callbacks handle platform-specific failures

- Support for Ranging to Accessories supporting Android is documented in 
- ANDROID_ACCESSORY_RANGING_README.md
---

## Setup & Installation

### Prerequisites

- **Android Studio** for Android development
- **Xcode** for iOS development  
- **Kotlin Multiplatform** plugin
- **UWB-capable devices** for testing

### Development Setup

1. **Clone the repository**:
   ```bash
   git clone <repository-url>
   cd "Multiplatform UWB"
   ```

2. **Open in Android Studio** with the Kotlin Multiplatform plugin installed

3. **Build the project**:
   ```bash
   ./gradlew build
   ```

### Running the Sample App

#### Android

Open the project in Android Studio and run the `composeApp` configuration on a UWB-capable device. No additional signing setup is needed.

#### iOS

**Simulator (no signing required):**

You can run the app on the iOS Simulator without any Apple Developer account or signing configuration:

```bash
./gradlew :composeApp:iosSimulatorArm64Run
```

Or open `iosApp/iosApp.xcodeproj` in Xcode and select a simulator target.

> **Note:** UWB (NearbyInteraction) and Bluetooth LE are not available on the simulator. The app will launch and render the UI, but scanning and ranging will not work.

**Physical device (signing required):**

To test on a physical device you need to configure code signing. A free Apple ID works — no paid developer account is needed.

1. Open `iosApp/iosApp.xcodeproj` in Xcode
2. Select the **iosApp** target → **Signing & Capabilities**
3. Check **Automatically manage signing**
4. Under **Team**, select **Add an Account...** and sign in with any Apple ID
5. It will appear as _"Your Name (Personal Team)"_

Alternatively, set your Team ID in `iosApp/Configuration/Config.xcconfig`:

```
TEAM_ID=YOUR_TEAM_ID_HERE
```
you will also need to set JAVA_HOME in the build phases or edit the  `iosApp/Configuration/Config.xcconfig`
from the console do `which java`, and put in the path to the folder containing the bin folder
like this 
```
which java
/opt/homebrew/opt/openjdk@17/bin/java
```
you need add the line
```
JAVA_HOME=/opt/homebrew/opt/openjdk@17
```


Free (Personal Team) provisioning profiles are valid for 7 days and must be renewed by re-building from Xcode.

### Using the Library Module

To integrate the `uwbmodule` in your own project:

```kotlin
// In your build.gradle.kts, add the module dependency
dependencies {
    implementation(project(":uwbmodule"))
}

// Or if published, use:
// implementation("com.dustedrob:uwbmodule:1.0.0")
```

### Android Configuration

Add required permissions to `AndroidManifest.xml`:
```xml
<uses-permission android:name="android.permission.BLUETOOTH" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" />
<uses-permission android:name="android.permission.BLUETOOTH_SCAN" />
<uses-permission android:name="android.permission.BLUETOOTH_ADVERTISE" />
<uses-permission android:name="android.permission.UWB_RANGING" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
```

> **Runtime permissions are the app's responsibility.** Declaring these in the manifest is not
> enough — `BLUETOOTH_SCAN`, `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, and `UWB_RANGING` are
> runtime ("dangerous") permissions that the app must request from the user before scanning or
> ranging. Note that `UWB_RANGING` (API 31+) is a **separate** permission that is *not* part of the
> "Nearby devices" group, so granting the Bluetooth permissions does not grant it; without it,
> ranging fails with `SecurityException: Caller does not hold UWB_RANGING permission`. moko-permissions
> does not model `UWB_RANGING`, so request it via the platform API. See `Permissions.android.kt` and
> `UwbDiscoveryViewModel.checkAndRequestPermissions()` in the sample app for a working example.

### iOS Configuration

Add required permissions to `Info.plist`:
```xml
<key>NSBluetoothAlwaysUsageDescription</key>
<string>This app uses Bluetooth to discover nearby UWB devices</string>
<key>NSBluetoothPeripheralUsageDescription</key>
<string>This app uses Bluetooth to advertise UWB capabilities</string>
```

### Accessory ranging (opt-in)

Beyond phone-to-phone ranging, the library can range with a UWB **accessory** (a Qorvo/NXP
board and similar), handled by profiles whose `exchange` is `ExchangeProtocol.AccessoryNotify`.
The two platforms use different accessory protocols:

- **iOS** uses Apple's **standard** Nearby Interaction Accessory Protocol
  (`NINearbyAccessoryConfiguration`), which works with stock accessory firmware. It is active
  whenever an accessory profile is present — no opt-in needed.
- **Android** uses a **bespoke** protocol (the phone acts as the FiRa controller and exchanges a
  `UwbSessionConfig` over BLE). It only works against **compatible custom accessory firmware**, so
  it is **off by default** and must be enabled explicitly.

To enable the Android accessory path, add an accessory profile *and* set
`enableAndroidAccessoryProtocol = true` on `BleDiscoveryConfig`:

```kotlin
managerFactory.createBleManager(
    BleDiscoveryConfig(
        profiles = listOf(LOCAL_PROFILE, QorvoNearbyProfile), // QorvoNearbyProfile is app-owned
        enableAndroidAccessoryProtocol = true,                // Android-only opt-in; default false
    )
)
```

When the flag is left `false`, `AccessoryNotify` profiles are ignored for discovery **on Android**
(a warning is logged), so Android phone-to-phone ranging is unaffected. The flag has no effect on
iOS — its accessory path is Apple's standard protocol and is always available. See
`AccessoryProfiles.kt` and `UwbDiscoveryViewModel` in the sample app for a working setup.

**How the Android exchange works (per accessory):**

1. Phone scans, discovers the accessory by its advertised UUID, and connects.
2. Phone writes an **init** command (`ANDROID_ACCESSORY_INIT_COMMAND`).
3. Accessory notifies back a `UwbSessionConfig` (its UWB address, etc.).
4. Phone acts as the FiRa **controller**: it assigns the session ID, static-STS key, channel, and
   preamble, starts ranging, and writes a **configure-and-start** command
   (`ANDROID_ACCESSORY_CONFIGURE_AND_START`) with that config back to the accessory.
5. On stop, the phone sends a **stop** command and disconnects.

The `UwbSessionConfig` wire format is little-endian to match the FiRa/UWB convention, so accessory
firmware can lay its struct out natively. The accessory firmware itself lives outside this
repository and must implement the matching protocol.

---

## Usage

### Basic Implementation

```kotlin
// Create managers using factory
val managerFactory = ManagerFactory(context) // Android context or iOS equivalent
val deviceDiscoveryManager = DeviceDiscoveryManager(
    managerFactory.createUwbManager(),
    managerFactory.createBleManager()
)

// Observe nearby devices
deviceDiscoveryManager.nearbyDevices.collect { devices ->
    devices.forEach { device ->
        println("Device: ${device.name}, Distance: ${device.distance}m")
    }
}

// Start discovery and ranging
deviceDiscoveryManager.startScanning()

// Stop when done
deviceDiscoveryManager.stopScanning()
```

### Session recovery and options

Sessions end on their own (the app is backgrounded, the radio hiccups, iOS suspends NearbyInteraction).
By default the library restarts a peer up to three times with doubling backoff, and also treats a
peer that reports ranging but delivers nothing for 10 s as ended. Tune or disable this with
`RecoveryPolicy`, and trigger a restart yourself when you know the cause has cleared (Android ends UWB
sessions of backgrounded apps, so retries made in the background just use up the attempts):

```kotlin
val deviceDiscoveryManager = DeviceDiscoveryManager(
    managerFactory.createUwbManager(),
    managerFactory.createBleManager(),
    RecoveryPolicy(autoRecover = true, maxAttempts = 3, backoffMs = 1_000, silentTimeoutMs = 10_000),
)

// e.g. from the app's foreground callback
deviceDiscoveryManager.restartFailedPeers()

// or one peer, from a retry button
deviceDiscoveryManager.restartPeer(peerId)
```

The sample app does both: `App.kt` calls `restartFailedPeers()` from a `LifecycleEventEffect` on
`ON_RESUME`, and a device in `DeviceState.Error` gets a Retry button. The library itself observes no
lifecycle, so this hook is the app's to provide.

Devices go through `DeviceState.Recovering` while a restart is pending; `EventType.SessionEnded` and
`EventType.RecoveryStarted` appear in `events`.

`UwbOptions` on the factory controls iOS camera assistance (used for direction on iPhones without
direction-capable UWB hardware). Disable it if you only need distance or the camera contention between
sessions is a problem; it has no effect on Android:

```kotlin
val managerFactory = ManagerFactory(context, UwbOptions(cameraAssistance = CameraAssistanceMode.Disabled))
```

### Integration with UI

```kotlin
class UwbDiscoveryViewModel(
    private val controller: PermissionsController,
    private val managerFactory: ManagerFactory
) : ViewModel() {
    private val deviceDiscoveryManager = DeviceDiscoveryManager(
        managerFactory.createUwbManager(),
        managerFactory.createBleManager()
    )
    
    val nearbyDevices = deviceDiscoveryManager.nearbyDevices
    val isScanning: StateFlow<Boolean>
    var permissionState: PermissionState
    
    fun toggleScanning() {
        // Handle scanning state with permission checks
    }
    
    fun requestPermissions() {
        // Request BLE and UWB permissions
    }
}
```

---

## Prerequisites

- **Android**: Requires Android 11 (API level 30) or higher and UWB-capable hardware.
- **iOS**: Requires iOS 14.0 or higher and UWB-capable hardware (iPhone 11 or newer).
- **UWB Chipset**: Devices must have UWB hardware to participate in the network.

---

## Dependencies

### Common Dependencies
- **kotlinx-coroutines**: For asynchronous operations
- **kotlinx-datetime**: For timestamp management
- **moko-permissions**: Cross-platform permission handling

### Android Dependencies
- **androidx.core.uwb**: Android UWB API
- **Android Bluetooth LE APIs**: Device discovery and advertising

### iOS Dependencies
- **NearbyInteraction**: iOS UWB framework
- **CoreBluetooth**: iOS Bluetooth LE framework

---

## API Reference

### DeviceDiscoveryManager
Main orchestrator class that combines BLE discovery with UWB ranging.

```kotlin
class DeviceDiscoveryManager(
    multiplatformUwbManager: MultiplatformUwbManager,
    bleManager: BleManager,
    recovery: RecoveryPolicy = RecoveryPolicy(),
    // false lists peers without ranging with them; pick them with connectPeer
    autoConnect: Boolean = true,
)

// Properties
val nearbyDevices: Flow<List<NearbyDevice>>
val events: Flow<DiscoveryEvent>          // lifecycle log, for debugging UI

// Methods
suspend fun startScanning()
suspend fun stopScanning()
suspend fun cleanup()
suspend fun capabilities(): UwbCapabilities   // what this radio can measure
suspend fun connectPeer(peerId: String)       // range with a listed peer
suspend fun disconnectPeer(peerId: String)    // stop, but keep it listed
suspend fun restartPeer(peerId: String)       // force one peer through discovery again
suspend fun restartFailedPeers()              // e.g. when the app comes back to the foreground
fun getConnectionConfig(peerId: String): UwbSessionConfig?
```

### UwbCapabilities
What the local radio measures, read from the platform at runtime. Angles are not a given: on iOS only
the U1 generation (iPhone 11 through 13) measures direction, so on anything newer an angle arrives
only with camera assistance, and with assistance off the library reports distance alone.

```kotlin
val caps = discoveryManager.capabilities()   // suspend: Android needs a GMS session scope

caps.supportsDistance          // false means UWB has nothing to offer here
caps.supportsDirection         // the radio measures direction itself
caps.supportsElevationAngle    // a numeric elevation angle (iOS: same answer as supportsDirection)
caps.supportsCameraAssistance  // iOS 16+ can derive direction from the camera; false on Android
caps.cameraAssistanceActive    // ...and UwbOptions allows it, so it will be used

caps.reportsAzimuth            // NearbyDevice.azimuth will be filled by the library
caps.reportsElevation          // NearbyDevice.elevation will be filled
```

Branch on `reportsAzimuth`: when it is false the app gets distance only, and anything bearing-shaped
(dead reckoning from distance samples plus device heading) is the app's own job.

### NearbyDevice
Data class representing a discovered device.

```kotlin
data class NearbyDevice(
    val id: String,
    val name: String,
    val distance: Double? = null,   // meters
    val azimuth: Double? = null,    // horizontal angle; null when unavailable
    val elevation: Double? = null,  // vertical angle; null when unavailable
    val verticalDirection: VerticalDirection? = null, // coarse above/below, when there is no angle
    val lastSeen: Long
)
```

### MultiplatformUwbManager
Cross-platform UWB ranging interface.

```kotlin
expect class MultiplatformUwbManager {
    fun initialize()
    fun startRanging(peerId: String)
    fun stopRanging(peerId: String)
    fun setRangingCallback(
        callback: (
            peerId: String,
            distance: Double,
            azimuth: Double?,
            elevation: Double?,
            verticalDirection: VerticalDirection?,
        ) -> Unit
    )
    fun setErrorCallback(callback: (error: String) -> Unit)
}
```

### BleManager
Cross-platform Bluetooth LE interface.

```kotlin
expect class BleManager {
    fun startScanning()
    fun stopScanning()
    fun advertise()
    fun stopAdvertising()
    fun setDeviceDiscoveredCallback(callback: (id: String, name: String) -> Unit)
}
```

---

## Contributing

Contributions are welcome! Please ensure you follow the existing code patterns and test on both platforms.

---

## License

Licensed under the **Apache License, Version 2.0**. See [LICENSE](LICENSE) for the full text.

    Copyright 2026 Roberto Betancourt

    Licensed under the Apache License, Version 2.0 (the "License");
    you may not use this file except in compliance with the License.
    You may obtain a copy of the License at

        https://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.

---

Build precise location-aware applications with Kotlin Multiplatform and UWB! 🚀
