# Isolation inspection APKs

With the local Android SDK, JDK 17 and offline Gradle dependencies, run:

```sh
scripts/inspection/build-apks.sh /path/to/source-checkout /path/to/new-output
```

Use the same builder checkout for both comparison sources. Both inputs build the ordinary production Java, Kotlin, resources and native libraries under `jp.nano.rawgallery` as their code namespace. Only the inspection Gradle invocation sets the installation IDs, overlays the debug manifest and replaces the Android test sources. The builder verifies the two signed binary manifests before copying `inspection.apk` and `inspection-test.apk` into the output directory alongside their manifests and `verified-apks.json`. The local debug signer must already match the approved fingerprint in the verifier.

The test runner component is `jp.nano.rawgallery.healthcheck.test/jp.nano.rawgallery.inspection.IsolationInstrumentation`. With `-e mode isolation` it verifies the clone's process UID, both APKs' assigned UIDs and private directory identities, checks the clone's media and Internet permission state, and creates and deletes an empty directory in its external cache. It reports fixed labels and booleans without starting an Activity. Device-side package availability, signature readback and comparison with the daily app's UID and storage are separate checks. The runner performs no photo reads or transfers.

For the synthetic RAW viewer comparison on a dedicated AVD, use
`-e mode foreground-preview-lanes -e expectedSerial true` for the serial control
and `-e mode foreground-preview-lanes -e expectedSerial false` for a candidate.
Both first check package, UID, permission and storage isolation. Reuse a single
inspection test APK for both app variants. This mode creates its own synthetic
inputs and never reads or copies a real photo.

Use the two inspection APKs only for the supported inspection modes. The inspection manifest has no launcher or USB alias, ShareProvider or broad media access. Keep Android runtime permission grants disabled for the inspection packages.

Every inspection build also runs the manifest verifier against five rejected permission, URI-grant and component mutations.
