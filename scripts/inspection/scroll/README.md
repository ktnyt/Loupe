# Owner-scoped scroll preflight

This profile is for the dedicated API 35 emulator approved in Loupe issue #319. It checks MediaStore capability with four generated JPEGs. It does not perform a timed scroll comparison or authorize physical-device use.

## Local build and verification

Use the builder from this directory and a clean, separate checkout of
`7cc3868a14fe966469dcf1413b12d2046eabb8c0`. The checkout must retain Git history and the canonical main ref for the version calculation. The Android SDK and offline Gradle cache must be available, and the local debug signer must match the pinned certificate. The build uses no release signing credentials.

```sh
scripts/inspection/scroll/build-apks.sh /path/to/pinned-checkout /path/to/new-output
PYTHONDONTWRITEBYTECODE=1 python3 scripts/inspection/scroll/test-verifier.py
```

Commit the inspection profile before building. The builder checks the profile against its Git tree before and after Gradle, rejects modified, ignored and untracked files, and builds from a private snapshot of the committed regular blobs. The signed source asset and the receipt for each APK include the captured `profile_tree` alongside the pinned product source.

The builder also rejects assume-unchanged and skip-worktree flags anywhere in the product checkout's Git index, including build scripts. It checks the index before and after Gradle.

The build produces `scroll-preflight.apk`, `scroll-preflight-test.apk`, their decoded binary manifests, and `verified-apks.json`. The receipt is written only after both APKs pass identity, manifest, source asset, signer, and hash checks. Install only a complete matching pair. The APKs use `jp.nano.rawgallery.scrollmeasure` and `jp.nano.rawgallery.scrollmeasure.test`. Neither requests Internet, media, or storage permissions. The target retains the normal boot permission for its persisted index job and its private signature permission. Its screens are private. The only exported components are job services protected by Android's system bind permission.

## Emulator gate and steps

Before installation, verify the dedicated emulator's ownership, API and selected serial. Compare both local APK hashes to the receipt. After installation, read back both APKs, verify their hashes and assigned UIDs, and check that media/storage/admin app-ops and incoming or outgoing URI grants are absent. Do not auto-grant permissions. Recheck before invoking a mode that writes.

The runner is `jp.nano.rawgallery.scrollmeasure.test/jp.nano.rawgallery.ScrollMediaPreflight`. Each invocation takes exactly `-e mode MODE -e session NONCE -e profileTree OID`. Supply the `profile_tree` from the verified build receipt. The runner checks the source asset in each installed APK against that value before accessing MediaStore. Use the same 16-character lowercase hexadecimal nonce across all four modes and run them serially. A successful operation reports `PASS` with Android result `-1`. A partial or failed operation reports a fixed reason and Android result `0`.

| Mode | Writes | Acceptance |
| --- | --- | --- |
| `guard` | No fixture writes | Verified package, profile tree, UIDs, private directories, permissions and grants. The direct cleanup check rejects a surviving item in a synthetic query. The product-shaped generic MediaStore Files query returns no visible photo or video. |
| `seed` | Four synthetic JPEGs and a private ledger | The clone seeds under `Pictures/Loupe319-<nonce>/`. Each published owner, item URI, path, size and byte hash is read back. The generic Files query returns exactly the four rows. |
| `probe` | Clone-private index and diagnostics only | Recheck the exact owned set. Call real `ContentResolver.loadThumbnail` for the four production-form Files URIs. Then attempt the normal Main screen and require a live owned-photo bitmap binding with a natural hardware draw and matching frame commit. |
| `cleanup` | Exact fixture rows only | Recheck ledger provenance, owner, URI, path, size and synthetic bytes before deletion. Confirm absence through the Images URI and the direct primary Files ID including pending and trashed entries. Retain the final private ledger. |

Check both query sides before interpreting the results. The same test APK has a second, SDK-only runner, `jp.nano.rawgallery.scrollmeasure.test/jp.nano.rawgallery.scrollmeasure.sentinel.ForeignMediaSentinel`. It targets TEST itself. The existing runner targets APP. Choose the runner explicitly and keep their invocations serial. The sentinel uses the same `-e mode MODE -e session NONCE -e profileTree OID` arguments and the same result-code rules. Its private ledger is independent of APP's ledger.

1. On the approved emulator, run the sentinel's read-only `guard`. It checks source and profile identity in both installed APKs, the pinned signer, TEST's process UID and attribution, and APP's distinct UID. A peer package visibility error blocks subsequent modes. Keep media read and write app-ops, non-isolated storage, management access and URI grants absent for both packages. Use no automatic permission-grant or non-isolated-storage flags.
2. After the write gate, use sentinel `seed` to publish one generated JPEG under `Pictures/Loupe319Foreign-<nonce>/`. Use sentinel `verify` before and after the APP `guard`/`seed`/`probe` sequence. It checks the row's owner, exact identity and bytes. APP receives no URI or grant for the sentinel and fails before reading bytes if its Files query returns an unexpected row.
3. After checking APP's cleanup and re-verifying the sentinel, use sentinel `cleanup`. It confirms exact bytes, records deletion intent, requires a typed delete count of one, and checks the direct primary Files ID including pending and trashed rows. Both fixture ledgers remain for readback before APK removal.

An existing sentinel ledger blocks any new insert. An unresolved `PLANNED`, `PENDING`, or `DELETE_INTENT` state blocks verification and cleanup. Preserve the installed test APK and private ledger if any operation fails. Interrupted inserts and partial writes require separate investigation. An empty emulator without the foreign sentinel demonstrates the own-row path only.

Main starts its normal permission flow if the platform requires it. Keep the grants absent. A missing, replaced or unconfirmed binding yields `PARTIAL` even after Files and Provider success. The hardware proof uses the current clone's private, bounded diagnostics and checks the still-visible bitmap request against the exact indexed owned set. It does not copy private log files or identity tokens to the host. Direct Provider calls and the Main proof are separate observations.

The ledger is synchronized before insertion and before deletion. An interrupted operation may leave an uncertain insertion or incomplete bytes. Preserve the clone, ledger and row evidence in that case. Cleanup refuses ambiguous rows. Do not broaden the delete, clear app data, or uninstall to hide the failure. After successful row cleanup, separately verify the sentinel and emulator state before removing the two known APKs. Physical installation, permissions, and shared MediaStore writes require a separate approved plan.
