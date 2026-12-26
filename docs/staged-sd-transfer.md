# Staged SD import and removable transfer

Purpose: finish verified SD intake without waiting for a slower removable destination, while preserving one photo and one relative-folder album throughout relocation. Issue #291 records authorization and development evidence.

## Behavior

SD imports whose selected destination is external first publish verified originals to internal MediaStore storage. The selected destination remains the source/destination classification and is pinned on each staged publication. Existing internal imports and other source routes retain their behavior. This is durable storage, not cache.

The app distinguishes SD intake from external transfer. A notification-backed transfer continues after leaving the activity and without the source SD. Only newly allocated staged publications enter the durable queue. Target absence, wrong card, permission loss, capacity or I/O failure retains the internal original and a recoverable waiting state. Jobs stay pinned when the global destination setting changes.

During staged SD intake, previously saved photos on a positively absent external volume are counted separately as deferred and unverified, with their receipts unchanged. New photos can still be ingested internally. A mismatch or I/O failure on an available saved copy remains an error; it is not a deferred success.

Album membership uses the complete intended relative folder, independently of physical storage identity. Exact relocation pairs appear once. Legacy SAF physical keys retain their identity; any display normalization happens at the album/index boundary.

## Persistence and deletion contracts

- Pending publication stores the intake token, exact internal row/revision, source and stored hashes/lengths, known source volume and pinned destination UUID. Verified receipt/content and the unique staged outbox are committed in one ledger transaction.
- A durable wake is scheduled before the cross-provider publication window. Restart recovery reconciles eligible verified pending publications even if the process died before the receipt/outbox commit and the source SD is absent. Unrelated adoption/deduplication does not create staged work.
- Use an isolated exact-item relocation journal; do not replace the manual batch or invoke its all-history planner. Preserve shared physical/logical identity mappings and exact visibility rules.
- Require exact source identity and exact ledger compare-and-set. Target identity uses the MediaStore volume version and row birth revision; refresh the row modification revision after owned writes. Whole-volume generation is not an immutable per-file identity.
- Copy, synchronize, verify published bytes/hash and metadata, commit history/alias remapping, then revalidate and delete only the proven internal source. Persist every recoverable publication/remap/deletion boundary. Keep an exact durable mapping for already-open viewer/share/editor references; recycled URIs never redirect unrelated photos.
- Waiting staged originals are excluded from manual moves and opt-in E2 cleanup at their destructive boundary under the common originals lock, including while the staged worker is stopped.

## Scheduling and USB

SD intake has priority. Reserve that priority before requesting transfer cancellation; wait for open files/USB sessions and media admission to close before intake proceeds. A one-shot BUSY result must not lose an accepted intake. Transfer retries cannot reclaim the gate during handoff.

Passive source metadata checks wait while the reader is reserved. A provider worker retains USB exclusion until its actual query closes, even if its caller has timed out. An accepted discovery with no confirmed source waits through the preceding USB handoff, then obtains a fresh card snapshot; confirmed selections still cancel on a real source change.

Active long transfers use an eligible notification-backed foreground service. Persist state and handle its timeout/cancellation. Background jobs perform bounded work/reconciliation under their own permitted lifecycle; they do not assume an exemption for starting another foreground service.

Resume only the owned pending copy, and verify the completed bytes before publication. Keep publication and published-content verification at separate durable boundaries so a bounded retry need not repeat both reads. A user-started foreground transfer remains eligible while a prior background worker closes its I/O; the Job yields before the service takes over.

Find the exact writable pinned destination first. With a positively observed complete USB/storage inventory, a supported known reader, existing permission, and exclusive idle admission, a bounded background claim/release may refresh a missing destination. Known source SD presence is allowed after its intake is idle; source absence is normal. Ambiguous/malformed/unavailable inventories never prove absence or authorize a claim.

A mount notification for the pinned UUID wakes the transfer even if MediaStore has not indexed that volume yet. When Android can already identify the destination, the transfer allows a bounded interval for storage and MediaStore readiness to converge before reporting it unavailable. Mounted/writable directory observation is eligibility only; real opens, row identity and content verification protect publication and deletion. No raw filesystem fallback, Shizuku, permission bypass, format or repair.

Background mount attribution stays pinned independently of current settings. Suppress delayed self-generated events without indefinitely suppressing a later genuine source insertion on the same connected reader. Permission recovery is an explicit foreground user action. Retry with backoff, not a tight USB reset loop.

## UI and acceptance

The import screen and storage screen show external transfer separately from SD intake: transferring, destination waiting, USB permission needed, retry delay, paused and complete. Provide explicit retry/resume and pause actions. A compact library status links to the transfer details. Use Material 3 components, wrapping labels, 48dp actions and polite accessibility status changes. Existing photo selection, sorting, editor/share behavior and settings remain intact.

Validate normal viewport/font and 320dp/font1.3 with Android captures and independent UI review. Meaningful synthetic tests cover publication/outbox crash recovery with source absent; relocation boundaries; wrong card/recycled row/no-clobber; priority handoff during copying/claim; E2/manual waiting-item exclusion; retained viewer/share/editor references; and target-only delayed mounts followed by real insertion. Main installation uses the official deployment/readback gate and a small real-card pilot. Source originals remain untouched.

Status: approved implementation contract; implementation and runtime verification are tracked in #291 and are not implied by this document.

## Measurement contract

Report physical read baselines separately from application throughput. `source_prepare_ns` covers the SD read, temporary internal copy and preparation checks; `internal_publish_ns` covers publishing the verified durable internal original and its receipt. These are application phases, not isolated device write speeds. Record bytes and the first saved and terminal times as well as listing/history time.

For external transfer, retain the existing copy-with-sync, source verification, target verification, allocation, publication, history and deletion counters. Count copied and completed bytes separately from verification bytes. When local diagnostics are enabled, expose only these closed numeric counters and fixed result labels to the diagnostic log stream so a long transfer can be measured without losing early samples to file rotation. Never log photo names, paths, identities or credentials.

Real-card measurement records format counts, selected bytes, cache/direct-I/O conditions, background/foreground state, charging and temperature conditions. Preserve source originals; compare saved bytes and hashes, and distinguish the small pilot from a subsequent resumed full-card run. Unavailable measurements remain unknown rather than zero.

### Published target revalidation

At the staged history-update boundary, a MediaStore rescan may advance only the published row's modification generation. Revalidate both copies and the original receipt before replacing that generation in the journal. The volume, epoch, URI, addition generation, recorded metadata, ownership and published state must still match. A changed journal, changed bytes or a receipt that has already moved prevents this repair. A successful recheck does not authorize deletion. The normal history remap and source deletion checks still apply.

If a resumed staged transfer cannot find its published target before history relocation, require two complete empty lookups of the exact URI. Also check the destination Files collection for the old ID or published path (including pending and trashed rows). A visible file or uncertain lookup blocks replacement. Only an unchanged journal, the receipt at the internal original, a verified source digest and a writable destination with the same epoch permit a new allocation. Restart at the normal copying boundary with a new token. Never adopt or delete a file by name. Once the receipt points to the destination, this recovery no longer applies.
