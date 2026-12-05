# BatteryTwin: Predictive Battery Intelligence

BatteryTwin is an Android app that acts as a **Battery Digital Twin**. Instead of reacting after the battery is already low, it predicts whether the device can finish the user's planned workload before the next charging opportunity, and adjusts device behavior ahead of time to improve the chance of completion.

## Problem Statement

Mobile systems detect "Battery is low" but do not reason about *"What sequence of activities will cause the battery to become insufficient for the user's future objective?"*

BatteryTwin answers: **Can the device complete the user's intended workload before the next charging opportunity?**

Example: *"I need navigation + camera + video recording for the next 90 minutes."*

## Features

| Feature | Description |
|---|---|
| Energy consumption monitoring | Live battery level, status, health and temperature, app CPU usage, and RAM usage |
| Workload prediction | CPU average plus trend, classified as Light, Moderate or High workload |
| Battery forecasting | Discharge rate from linear regression on recent real readings, with estimated time remaining |
| Future-task simulation | Pick tasks, duration and time to next charge; a minute-by-minute simulation gives the battery at the charger and the probability of completing the workload |
| Adaptive resource management | Recommended actions per task (for example 1080p instead of 4K, lower GPS rate, 30 FPS cap), re-simulated with the savings applied |
| Live adaptive action | Lowers screen brightness on tap, or automatically when the plan is at risk (below 80% likely), and can restore the original value |
| Calibration | Measures real battery drain for a task on your device and replaces the default estimate in all simulations |
| Comparison with conventional management | Graph and table comparing a reactive battery saver (triggers at 20%) against the predictive BatteryTwin plan |

## How It Works

1. **Monitor.** Every 2 seconds the app reads battery, CPU and RAM data from Android system APIs.
2. **Predict.** Each task has an energy profile (default estimate or calibrated). The simulation combines task costs, background drain, network signal and temperature, and projects the battery level minute by minute until the charger.
3. **Decide.** A completion probability is computed using a normal distribution with a 20% consumption uncertainty and a 5% safety reserve.
4. **Adapt.** If the plan is at risk, the adaptive plan applies per-task savings, and the app can lower screen brightness.
5. **Compare.** The conventional (reactive) outcome and the BatteryTwin (predictive) outcome are shown side by side.

## Tech Stack

Android, Kotlin, Gradle, Android Studio, Android Emulator, Jetpack Compose, Material 3, Compose Canvas, Kotlin Coroutines, BatteryManager, ActivityManager, Debug.MemoryInfo, Process / SystemClock, Settings.System (WRITE_SETTINGS), SharedPreferences, Linear regression, Normal distribution (error function), Minute-by-minute simulation.

## Setup

1. Create a new Android Studio project (Empty Activity, Jetpack Compose) with package name `com.batterytwin.app`.
2. Replace `app/src/main/java/com/batterytwin/app/MainActivity.kt` with the `MainActivity.kt` from this repository.
3. Add this line to `app/src/main/AndroidManifest.xml`, inside `<manifest>` and above `<application>`:

   ```xml
   <uses-permission android:name="android.permission.WRITE_SETTINGS" />
   ```

4. Make sure your Compose BOM is 2023.08 or newer and `androidx.compose.material3` is a dependency.
5. Sync Gradle and run on an emulator or a physical device.

## How to Demo

1. Open the app and leave it running for a few minutes so the forecast and history graph collect real readings.
2. In **Future Task Simulation**, select Navigation + Camera + Video Recording, set the duration to 90 min and the next charge to about 180 min.
3. Read the **Can the device finish the workload?** card and the yellow vs green comparison graph.
4. Lower the emulator battery (Extended controls, Battery) to around 40% to see the two plans diverge.
5. Tap **Grant permission**, enable "Allow modifying system settings", then tap **Apply** to dim the screen. Tap **Restore** to undo it. Turn on **Auto-apply** to let BatteryTwin do it when the plan is at risk.
6. To calibrate, unplug the device, tap **Start calibration**, use a task for 10+ minutes, then tap **Stop and save**. On the emulator, set the battery to Discharging and lower the level 2% or more; the result is for testing the flow only.

## Limitations

- Per-task energy rates are estimated profiles until calibrated. Android does not let normal apps read per-app GPU or sensor power.
- GPU, sensor usage, display activity and user routine are not measured. Network condition is a manual weak-signal switch, and the charging opportunity is set by a slider.
- Workload prediction uses the CPU usage of the BatteryTwin process only, not the whole device.
- Only screen brightness is changed automatically. The other adaptive actions are recommendations.
- The conventional curve is a model of Android's 20% battery saver, not a measured run.
- The completion probability is a model, not a guarantee.
- `WRITE_SETTINGS` is suitable for a prototype but is a restricted permission for Play Store apps.

## Future Work

- Read display state and brightness, network type and signal strength
- Learn the user's charging routine to predict the next charging opportunity
- Apply more adaptive actions (frame rate, sync, GPS rate)
- Persist battery history across sessions

## License

Add a license of your choice (for example MIT).
