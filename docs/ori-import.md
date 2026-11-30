# ORI original import

Purpose: import Olympus/OM SYSTEM `.ORI` originals without losing their bytes or
silently treating them as a renamed `.ORF`. Issue #292 tracks implementation and
verification; importing existing ORF/JPEG files retains its current behavior.

## Classification and identity

- Recognize `.ori` case-insensitively as RAW in the existing camera import entry
  points: registered SD, USB storage, MTP filename selection and E-P7 Wi-Fi listing.
  Do not expand any other protocol's supported formats as part of this change.
- Newly allocated originals retain the source `.ORI` extension and bytes. Use the
  Olympus RAW MIME family already used by `RawFormats`, but verify the provider's
  actual published name rather than assuming that MIME implies extension retention.
- Keep ORF, ORI and JPEG siblings with distinct source hashes as distinct originals.
  A matching basename or capture time is not a deduplication proof. Exact identical
  byte content retains the existing content-deduplication contract and is reported
  as a content match; do not change the common ledger schema for this extension.
- Do not apply EXIF offset repair to ORI originals or accept an ORI legacy match
  based on normalized, different bytes. Source and stored SHA-256 and length must
  match for a newly saved ORI. Existing repair behavior for other formats is unchanged.

## Storage and recovery

The existing publication, source identity, verified-byte, history, and no-clobber
contracts remain authoritative. An SD import directed to removable storage uses
the internal durable intake and pinned asynchronous transfer described in
`staged-sd-transfer.md`. No source originals are renamed, modified, or deleted.

The registered SD path still requires the bounded, verified MediaStore original
mapping described in `camera-differential-import.md`. Do not add a generic SAF,
raw USB, privilege or permission bypass. Index-pending originals remain deferred
and visible as unverified; retries do not count them as imported. Published
internal and external copies must preserve `.ORI` and original bytes.

## Preview and original export

Use existing extension-aware discovery, RAW preview and original-export paths.
An embedded preview is not a full RAW demosaic. Preserve the source extension for
a newly stored original and its original-format export. Do not create a JPEG
original merely because it is used as a preview. Files without a usable preview
retain the original and the existing explicit unavailable-preview/retry state;
do not claim that every ORI file has a decodable embedded JPEG.

## Verification boundaries

The CC0 Olympus E-M5 Mark II sample recorded in `raw-sample-manifest.json` supplies
an independent actual-file fixture. Downloaded bytes must match the recorded SHA;
the source data and user originals are not committed or uploaded. The user card's
five ORI files are paired with same-stem ORF/JPEG but have distinct SHA-256 values
in the existing source manifest. For that unchanged card the supported input count
becomes 2,723 (2,559 RAW and 164 JPEG), a five-file increase.

Check RAW/JPEG filtering; same-stem distinct originals and repeated-import counts;
provider filename/MIME; byte equality before and after external transfer; legacy
normalized-match rejection; preview extraction and original export. Use isolated
Android data for failure/synthetic cases. Actual card mapping, source/saved SHA,
preview and repeated import are separate physical-device checks, not inferred
from host or emulator success. Missing hardware or camera protocols stay explicitly
unverified. Preserve existing user history, source grants, settings and API data.
