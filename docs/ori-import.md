# ORI original import

Purpose: import Olympus/OM SYSTEM `.ORI` originals without losing their bytes or
silently treating them as a renamed `.ORF`. Issue #292 tracks implementation and
verification; importing existing ORF/JPEG files retains its current behavior.

## Classification and identity

- Recognize `.ori` case-insensitively as RAW in the existing camera import entry
  points: registered SD, USB storage, MTP filename selection and E-P7 Wi-Fi listing.
  Do not expand any other protocol's supported formats as part of this change.
- Newly allocated originals retain the source `.ORI` extension and bytes. Use the
  Olympus RAW family for application classification and original export. Public
  MediaStore ORI rows use `application/octet-stream` where Android has no ORI
  filename mapping; verify their actual name and bytes through volume-specific
  Files URIs. Other formats retain their existing Images publication contract.
- Keep ORF, ORI and JPEG siblings with distinct source hashes as distinct originals.
  A matching basename or capture time is not a deduplication proof. Exact identical
  byte content retains the existing content-deduplication contract and is reported
  as a content match; do not change the common ledger schema for this extension.
  A current ledger match whose stored byte witness differs from its source witness
  (for example a normalized ORF) is not an exact saved ORI match. Reject that reuse
  with an explicit conflict before known/offline or content-dedup shortcuts,
  retaining the existing original and ledger. Do not replace it or report the ORI
  as saved. Identical source and stored witnesses retain the cross-filename and
  extension content-dedup contract.
- Do not apply EXIF offset repair to ORI originals or accept an ORI legacy match
  based on normalized, different bytes. Source and stored SHA-256 and length must
  match for a newly saved ORI. Existing repair behavior for other formats is unchanged.

## Storage and recovery

The existing publication, source identity, verified-byte, history, and no-clobber
contracts remain authoritative. An SD import directed to removable storage uses
the internal durable intake and pinned asynchronous transfer described in
`staged-sd-transfer.md`. SD source originals are not renamed, modified, or deleted.
MTP retains its existing explicit `deleteAfterImport` preference and only applies
it after a newly saved original is verified; this change does not enable that
preference or change other formats' deletion behavior.

The registered SD path still requires the bounded, verified MediaStore original
mapping described in `camera-differential-import.md`. Do not add a generic SAF,
raw USB, privilege or permission bypass. Index-pending originals remain deferred
and visible as unverified; retries do not count them as imported. Published
internal and external copies must preserve `.ORI` and original bytes.

## ORI publication and relocation

On providers without an ORI filename mapping, allocate the same owned pending
photo row using a supported Olympus RAW MIME and an explicitly planned opaque
`.orf` temporary name. Record that pending name before insertion. Canonicalize
and durably attach the row's volume-specific Files URI before further writes.
The temporary row stays unpublished and is not an extra companion/helper photo.
Write and verify the unchanged ORI bytes under the existing ownership, epoch,
birth/modification revision and exact-row compare-and-set checks.

Publish that same Files row with the intended `.ORI` final name,
`application/octet-stream`, and nonpending status. Use only the provider's
supported update in the unchanged relative folder. Verify the published name,
original extension, folder, exact bytes and row identity before committing the
receipt. Preserve the source EXIF and the ledger capture timestamp unchanged.
Android generic-file publication/scanning may clear provider `DATE_TAKEN`; a null
provider date is expected for a verified ORI Files row and is not a missing
original or a replacement identity. A nonnull provider date must remain compatible
with the pinned metadata. Keep the existing gallery capture ordering from parsed
original metadata and the durable source capture record. When a verified source
capture is available, do not substitute import time for a missing provider date
or rewrite the original. Provider
collision suffixes remain permitted only under the existing no-clobber policy while preserving `.ORI`; do not adopt a same-name
sentinel. No fake row, related sibling dependency, raw filesystem rename or new
permission is part of this publication path.

Treat these verified ORI Files identities consistently in pending recovery,
legacy/history classification, gallery revision/original reads, staged relocation,
manual moves and destructive cleanup guards. Do not interpret disappearance from
Images as deletion. Keep all existing safety checks; do not broadly accept an
arbitrary Files URI or weaken path/ownership/hash proof. External relocation uses
the same pending-to-Files publication transition and exact pinned destination.
Interrupted publication and transfer must reconcile the same durable row without
creating duplicate originals or deleting an unverified source. No ledger schema
change follows merely from storing a canonical Files URI.

## MTP proof and manual deletion boundaries

ORI MTP intake must not treat a filename/size/timestamp history key as proof of
current source content or a readable saved original. Re-read the bounded source
and apply the existing exact-byte ledger/publication proof before reporting a
content match. Repeated confirmation of the same camera key and proved destination
must not append duplicate history. Preserve the existing reappearing-deleted-file
notice only after a byte-identical destination is proved; scope deletion status
to that exact destination so same-metadata, different-content originals keep
separate history. Validate the declared positive size against `CameraImportFile.MAX_BYTES`
before creating the transfer cache; enforce that declared bound during transfer,
including a bounded end check, and preserve cancellation and temporary cleanup.
A short, excess, failed or cancelled transfer creates no receipt and authorizes
no source deletion. Existing non-ORI MTP behavior is outside this extension.

For manual ORI relocation, retain verified source and target file descriptors
through the final destructive boundary, as for a staged original. Immediately
before source deletion, require exact SHA/length, descriptor linkage and unchanged
file witnesses, current owned row/volume identity, and source row birth in the
delete comparison. A same-length raw destination write before a provider revision
notification must retain the source and report failure. Retain existing history,
retry and remapping behavior; do not expand this change to other file formats.

## Pending originals and SAF gallery discovery

Unpublished provider-managed originals are private to the publication flow. In
local ExternalStorageProvider SAF trees under the managed CameraSync folder,
exclude the provider-emitted physical `.pending-<digits>-<name>` wrapper before
RAW discovery, gallery indexing or metadata/preview descriptor opens. Version the
existing source-rule freshness signature once so the first ordinary refresh also
removes private entries cached before this rule, without clearing metadata or
changing the database schema. A pre-update cached photo may bind before that
asynchronous refresh: reject the same managed pending SAF identity at the
library descriptor-read boundary before provider I/O as well. Retain ordinary
MediaStore publisher verification of its owned pending row. This also
covers existing RAW formats such as RW2. The persisted tree grant does not make
an unpublished original a gallery photo. A SAF read can trigger the provider's
media scanner before the open is refused; do not rely on that refusal to avoid
metadata changes during publication.

Use the physical document-ID basename and the exact provider/managed-folder
boundary, not a generic hidden-file rule. Ordinary hidden originals, unwrapped
names, malformed/near-miss wrappers and unrelated document providers retain their
current eligibility. Do not add per-photo publication queries, another store or
permission, weaken row/date/hash publication checks, or suppress the real gallery
to make tests pass. Hold a synthetic publication with the activity and grants
active: raw SAF children must show the exact physical pending file while normal
library scan/index excludes it. Resume publication and verify the final `.ORI`,
exact bytes/receipt and existing cross-volume identity checks.

## READY metadata revision recovery

An owned pending ORI with a durable READY pin may acquire a newer provider
modification generation without changing its original bytes. A new generation
alone does not authorize publication. Revalidate the exact concrete Files URI,
volume epoch, row birth, owner, pending name/folder/MIME/status and original
source/stored hash and length. The capture timestamp must remain compatible
with the enrolled source capture, including an allowed null value; a different
nonnull timestamp never authorizes a new capture value.

If one completed hash pass observes only a strictly advancing modification
generation with the same enrolled identity and shape, discard the unstable
result and allow at most one fresh full verification. Every accepted pass must
have stable before/after row state and volume epoch. Byte/length failures,
identity or epoch changes, cancellation and I/O errors never authorize retry.
A stable first pass already at a newer generation needs no extra full read.

Refresh only the READY revision, using a ledger compare-and-set that includes
READY state, token, exact URI and old encoded revision plus the enrolled content
witness. A lost comparison retains the pending row and stops publication. Keep
replacement/content checks, the exact fresh pending-row publish comparison,
published-byte verification and atomic receipt/outbox commit. Repeated churn
retains READY without receipt, deletion or reallocation. Recovery after a crash
must reconcile the same row and current verified pin. Other formats retain their
existing publication behavior.

## Preview and original export

When completed original metadata inspection finds no capture EXIF, use a positive
receipt capture only with a unique current URI/hash/length witness and one
nonconflicting positive capture value. Batch exact concrete Files URI lookups.
Missing metadata caches, conflicting receipts and unknown dates do not establish
that witness. Before the first display fallback, verify original bytes and the
owned published ORI row before and after the read. A SAF-preferred document must
also be proven to refer to the same file, rather than matching a path or size.

Reuse the existing gallery index only for an identical canonical URI, volume
epoch, birth/modification revision, size and receipt-candidate fingerprint. A
forced refresh of that verified revision must not reread the full original.
Changed receipts or media invalidate the proof; read errors and cancellation do
not become a permanent negative result. Keep verification off the UI thread and
preserve cancellation. A proof already reading must also yield to newly accepted
foreground intake at a bounded stream boundary and release its existing metadata
lease; it must not make intake wait for the full optional hash.

Distinguish a deferred proof (busy, preempted or temporarily unreadable) from an
actual identity/content/receipt mismatch. Deferred work stays retryable by an
ordinary refresh after admission is available; it must not mark a failed proof
fresh for the normal index interval. Retain prior display date/proof only when
its complete identity and current receipt witness still match, and reuse that
positive proof without another full hash when retrying. Actual mismatches or
conflicting receipts invalidate it. Publishing other photos must not permanently
cache a deferred date as unknown. Do not change the SD-source attestation table,
provider metadata, backup metadata or archive/tag identities for this display fallback.
After move byte verification, the same exact receipt witness may supply the
existing move identity's sort time before remapping history, including when the
gallery has never been opened. Unknown or conflicting proof never borrows a date
from a stale or unrelated row.

Use existing extension-aware discovery, RAW preview and original-export paths.
An embedded preview is not a full RAW demosaic. Preserve the source extension for
a newly stored original and its original-format export. Do not create a JPEG
original merely because it is used as a preview. Files without a usable preview
retain the original and the existing explicit unavailable-preview/retry state;
do not claim that every ORI file has a decodable embedded JPEG. A completed scan
with no embedded JPEG is a stable no-preview result for that original revision,
not a temporary read failure. It must not keep the entire gallery index retryable
on every ordinary refresh. Keep missing/cold metadata and actual I/O denial,
busy or cancellation distinguishable and retryable. Preserve original export and
the existing explicit preview-unavailable/retry UI for previewless originals.

## Verification boundaries

The CC0 Olympus E-M5 Mark II sample recorded in `raw-sample-manifest.json` supplies
an independent actual-file fixture. Downloaded bytes must match the recorded SHA;
the source data and user originals are not committed or uploaded. The user card's
five ORI files are paired with same-stem ORF/JPEG but have distinct SHA-256 values
in the existing source manifest. For that unchanged card the supported input count
becomes 2,723 (2,559 RAW and 164 JPEG), a five-file increase.

Check RAW/JPEG filtering; same-stem distinct originals and repeated-import counts;
provider filename/MIME, empty-album allocation, same-name sentinel protection,
unchanged logical capture metadata despite a null provider date after scan,
publication/receipt crash recovery; byte equality
before and after external transfer; legacy
normalized-match rejection; preview extraction and original export. Use isolated
Android data for failure/synthetic cases. Actual card mapping, source/saved SHA,
preview and repeated import are separate physical-device checks, not inferred
from host or emulator success. Missing hardware or camera protocols stay explicitly
unverified. Preserve existing user history, source grants, settings and API data.
