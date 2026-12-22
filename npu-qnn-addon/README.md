# npu-qnn-addon — optional QNN Play Feature Delivery split

Master Plan §3.3: the base `prodRelease` APK stays **100 % CPU-only**
(ONNX Runtime 1.31.0, zero QNN/NNAPI/SNPE/HTA/DSP libraries). Qualcomm’s
QNN runtime is delivered only as an opt-in **Play Feature Delivery**
on-demand split (`dist:fusing dist:include="false"`), requested at
runtime via `SplitInstallManager` on Snapdragon devices. Nothing here is
in the default build.

## Enabling

The module is gated behind a Gradle property (default `false`) in both
`settings.gradle.kts` (inclusion) and `app/build.gradle.kts`
(`dynamicFeatures`), so default prodRelease/CI builds never configure it:

```
./gradlew -PenableNpuQnnSplit=true :npu_qnn_addon:tasks --group=build
```

(The Gradle project path is `:npu_qnn_addon` mapped onto this
`npu-qnn-addon/` directory in `settings.gradle.kts`, because AGP
feature names allow only letters, digits and underscores.)

## Libraries (opt-in, never checked in)

**No Qualcomm binaries are committed to this repository**, and
`src/main/jniLibs/` is gitignored. To build a shippable split, place the
`.so` files extracted from the published artifacts under
`src/main/jniLibs/arm64-v8a/`:

- `com.qualcomm.qti:onnxruntime-android-qnn` (MIT) →
  `libonnxruntime_providers_qnn.so`
- `com.qualcomm.qti:qnn-runtime` →
  `libQnnHtp.so`, `libQnnGpu.so`, `libQnnSystem.so`, and the per-gen
  `libQnnHtpV{73,75,79,81}{Stub,Skel}.so`

Redistribution: the QNN runtime artifacts are licensed by Qualcomm for
application redistribution under Qualcomm’s terms — review the license
in the published AAR before shipping any split built from them. Do not
commit the extracted libraries; fetch them in the release job that
builds the split.

## Pinning and audit (fail closed)

Before shipping, fill each shipped library’s exact `bytes` and 64-hex
`sha256` into the `npu_qnn_feature_split` profile of
`tools/apk-so-allowlist.json` (the checked-in entries start `null` =
unpinned). Then audit the built feature split:

```
tools/audit-apk.sh --profile npu_qnn_feature_split <split.apk>
```

The audit hard-fails on any `.so` not listed in `allowed_libs`, any
listed `.so` whose pin is null/unset/placeholder or whose SHA-256 does
not match, any `libSNPE*` / `libhta*` / `libneuralnetworks*` /
`libcdsprpc*` / `libadsprpc*`, and any `.so` whose ELF `PT_LOAD`
alignment is below 16 KiB (`0x4000`). Unpinned QNN libraries are never
allowed through on a wildcard.
