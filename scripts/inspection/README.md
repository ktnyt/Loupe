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

## Synthetic shell-to-clone handoff

Use the same inspection runner with one of the following modes and `-e session <nonce>`. The nonce must contain exactly 16 lowercase hexadecimal digits. Both arguments are required. These modes run the package, UID, permission and private-storage checks before touching the handoff directory. They do not start an Activity.

- `synthetic-handoff-prepare` creates a fresh `loupe-handoff-<nonce>` directory in the clone's primary external cache and records the filesystem's directory identity in its internal cache. A missing identity fails the check.
- After prepare succeeds, the device shell can write the exact ASCII string `LOUPE_SYNTHETIC_HANDOFF_V1` followed by a single newline to `synthetic.bin` in that directory. Use only the primary external cache of the verified Android user at `Android/data/jp.nano.rawgallery.healthcheck/cache`. Finish the write before running verify or cleanup.
- `synthetic-handoff-verify` requires the marked directory to contain only the regular file `synthetic.bin` and compares its size and contents with the fixed payload.
- `synthetic-handoff-cleanup` verifies the marked directory's identity and removes the known file, directory and private marker. If the directory was replaced, or an unexpected entry or link is present, it refuses cleanup. Remove only an extra that the test operator deliberately created, then retry cleanup.

A successful mode prints `PASS` followed by the mode name. The modes carry synthetic bytes only. The directory identity uses the filesystem's file key. Use a fresh session per trial and finish each shell write before proceeding. The check assumes independent operations with no concurrent writer. A filesystem may reuse a file key after deletion, so the key is only a replacement check while the original identity remains distinct.

The builder runs the filesystem guard checks with JDK 17 before compiling the APKs. To run them separately from the repository root:

```sh
probe_classes=$(mktemp -d)
javac -d "$probe_classes" \
  scripts/inspection/instrumentation/java/jp/nano/rawgallery/inspection/SyntheticHandoffChecks.java \
  scripts/inspection/SyntheticHandoffHostChecks.java
java -cp "$probe_classes" jp.nano.rawgallery.inspection.SyntheticHandoffHostChecks
```

## RW2 input for a physical comparison

The clone derives its version code and name from the builder checkout's local
`origin/main`. The comparison app APKs must share that version so the operator
can update the verified clone across source revisions. The build verifies the
packaged app version before publishing the APKs to its output directory.

The separate `raw-input-prepare`, `raw-input-verify`, and `raw-input-cleanup` modes
take the same `session` argument as the synthetic handoff. After prepare, the
device-only transfer must make `input.rw2` and `input.sha256` in the clone's
primary external cache directory `loupe-raw-handoff-<nonce>`. The digest file
contains exactly 64 lowercase ASCII SHA-256 digits and one trailing LF.
Complete and close both writes before verifying. Use a fresh nonce for each
handoff. A valid digest proves agreement with the supplied bytes. The operator
confirms the source is the one input approved for the test.

Verify checks the ownership of both directories, file types, size, space for
the private seed and trial copies, digest, RW2 header and embedded JPEG bounds.
It keeps a read-only copy under the clone's private cache and removes the external
transfer files after success. It returns only the input size, embedded JPEG
dimensions and orientation. Failure output contains fixed status labels.
The separate trial reads only the verified private copy and rechecks its digest.
Keep it through the planned trials, then use cleanup to remove this session's
known files. Stop if a directory was replaced or contains unexpected entries.
