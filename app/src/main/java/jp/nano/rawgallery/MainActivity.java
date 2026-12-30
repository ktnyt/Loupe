package jp.nano.rawgallery;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.*;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.snackbar.Snackbar;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import jp.nano.rawgallery.OperationBreadcrumbs.Phase;
import jp.nano.rawgallery.OperationBreadcrumbs.Result;
import jp.nano.rawgallery.StorageDiagnostics.AlbumAction;
import jp.nano.rawgallery.camera.ImportProgress;
import jp.nano.rawgallery.gallery.LibraryScreen;

public final class MainActivity extends DiagnosticActivity {
  private static final int BG = GalleryUi.BG,
      PANEL = GalleryUi.PANEL,
      TEXT = GalleryUi.TEXT,
      MUTED = GalleryUi.MUTED,
      ACCENT = GalleryUi.ACCENT;
  private final ExecutorService scans = new DiagnosticExecutor("MainActivity.scans", 1),
      actions = new DiagnosticExecutor("MainActivity.actions", 1);
  private final DiagnosticExecutor images = new DiagnosticExecutor("MainActivity.images", 2);
  // Selected burst frames must not queue behind slow provider reads for the strip.
  private final DiagnosticExecutor burstFrames =
      new DiagnosticExecutor("MainActivity.burstFrames", 1);
  private final DiagnosticExecutor importedTiles =
      new DiagnosticExecutor("MainActivity.importedTiles", 1);
  private final Handler main = new Handler(Looper.getMainLooper());
  private final LruCache<String, Bitmap> thumbs =
      new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        protected int sizeOf(String k, Bitmap b) {
          return b.getAllocationByteCount();
        }
      };
  // Access under the thumbs monitor so eviction and in-flight cache admission are atomic.
  private long thumbCacheEpoch;
  private final Set<ImageLoad> scrollingThumbnails = new HashSet<>();
  private final Map<Bitmap, PhotoMove.StagedRead> thumbnailProofs = new WeakHashMap<>();
  private Map<String, Bitmap> relocatedThumbnails = Map.of();
  private final ExecutorService historyReads = new DiagnosticExecutor("MainActivity.history", 1);
  private Map<String, List<ShareHistoryUi.Item>> shareHistory = Collections.emptyMap();
  private boolean historyLoaded,
      historyReadFailed,
      historyReading,
      historyReload,
      historyForeground,
      historyAnimating;
  private Runnable refreshShareBadges = () -> {}, refreshShareInfo = () -> {};
  private Runnable refreshSingleBest = () -> {};
  private Runnable refreshExpandedChoice = () -> {};
  private boolean expandedRankUnavailable;
  private AlertDialog shareHistoryFailure;
  private final SharedPreferences.OnSharedPreferenceChangeListener historyChanges =
      (prefs, key) -> {
        if ("revision".equals(key)) loadShareHistory();
        if ("failure_revision".equals(key)) showShareHistoryFailure();
        if ("write_failed".equals(key)
            && !prefs.getBoolean(key, false)
            && shareHistoryFailure != null) shareHistoryFailure.dismiss();
      };

  private List<ShareHistoryUi.Item> historyFor(PhotoRepository.Photo photo) {
    try {
      var current = shareHistory.getOrDefault(photo.historyId(), Collections.emptyList());
      if (photo.records == null || !photo.recordsCurrent()) return current;
      for (String key : photo.records.aliases()) {
        if (!key.equals(photo.records.history()) && shareHistory.containsKey(key))
          current = ShareHistoryUi.merge(shareHistory.get(key), current);
      }
      return current;
    } catch (IOException unavailable) {
      return Collections.emptyList();
    }
  }

  private void loadShareHistory() {
    if (isDestroyed()) return;
    if (historyReading) {
      historyReload = true;
      return;
    }
    historyReading = true;
    historyReads.execute(
        () -> {
          Map<String, List<ShareHistoryUi.Item>> loaded = null;
          try {
            loaded = ShareHistoryUi.load(getApplicationContext());
          } catch (RuntimeException ignored) {
          }
          Map<String, List<ShareHistoryUi.Item>> result = loaded;
          main.post(
              () -> {
                historyReading = false;
                if (isDestroyed()) return;
                historyReadFailed = result == null;
                historyAnimating = historyLoaded && result != null;
                boolean added = false;
                if (historyAnimating)
                  for (String key : result.keySet())
                    if (ShareHistoryUi.added(
                        shareHistory.getOrDefault(key, Collections.emptyList()), result.get(key))) {
                      added = true;
                      break;
                    }
                if (result != null) {
                  shareHistory = result;
                  historyLoaded = true;
                }
                if (added && historyForeground)
                  Toast.makeText(this, "共有の記録を更新しました", Toast.LENGTH_LONG).show();
                if (grid != null && grid.isAttachedToWindow()) grid.invalidateViews();
                refreshShareBadges.run();
                refreshShareInfo.run();
                historyAnimating = false;
                if (historyReload) {
                  historyReload = false;
                  loadShareHistory();
                }
              });
        });
  }

  private void showShareHistoryFailure() {
    if (!historyForeground || isDestroyed() || shareHistoryFailure != null) return;
    SharedPreferences prefs = getSharedPreferences(ShareHistoryReceiver.PREFS, 0);
    if (!prefs.getBoolean("write_failed", false)) return;
    GalleryUi.Sheet sheet = new GalleryUi.Sheet(this);
    sheet
        .setTitle("共有の記録を保存できませんでした")
        .setMessage("前の記録は残っています。写真の共有はやり直しません。")
        .setNegativeButton(
            "閉じる",
            (d, w) -> {
              if (!ShareHistoryReceiver.canRetry()) prefs.edit().remove("write_failed").apply();
            });
    if (ShareHistoryReceiver.canRetry())
      sheet.setPositiveButton(
          "もう一度保存", (dialog, which) -> ShareHistoryReceiver.retryLater(getApplicationContext()));

    shareHistoryFailure = sheet.create();
    shareHistoryFailure.setOnDismissListener(dialog -> shareHistoryFailure = null);
    shareHistoryFailure.show();
  }

  private PhotoRepository repository;
  private static final int PHOTO_TILE_HEIGHT_DP = 96;
  private RankingStore rankingStore;
  private RankingStore watchedRankingStore;
  private RankingStore.Subscription rankingSubscription;
  private RankingStore.Snapshot observedRanks, cachedRanks, displayedRanks;
  private boolean rankingForeground;

  private StatusView rankEmpty;
  private LinearLayout rankFilterFailure;
  private boolean rankFilterReadFailed;
  private PhotoFilterSheet rankFilterSheet;
  private RankingStore.Burst rankingBasis;
  private boolean rankingBusy;
  private final List<View> rankingActions = new ArrayList<>();
  private TextView rankingSaveStatus;
  private SharePreparation sharePreparation;
  private ShareCapacityChecks shareCapacity;
  private ShareUi.Menu capacityMenu;
  private List<List<Integer>> bundles = new ArrayList<>();
  private int indexedBurstGapMillis;
  private List<Integer> burstMembers;
  private TextView burstTitle;
  private List<List<Integer>> displayed = new ArrayList<>();
  private List<PhotoRepository.Photo> photos = new ArrayList<>();
  private LinearLayout root, body;
  private TextView subtitle;
  private ScrollingGrid grid, albumGridView;
  private List<GalleryIndex.Album> shownAlbums;
  private BaseAdapter albumAdapter;
  private boolean awaitingPhotoStatus;
  private LinearLayout listHeader;
  private final LibraryPositions positions = new LibraryPositions();
  private boolean libraryAlbums = true;
  private String allPhotosFilter = "すべて";
  private int allPhotosRankFilter;

  private void rememberGallery() {
    if (!albumHome && !detail) positions.remember(grid, photos, displayed);
    if (!albumHome && !detail && albumFolder == null && burstMembers == null) {
      allPhotosFilter = filter;
      allPhotosRankFilter = rankFilter;
    }
  }

  private void rememberAlbums() {
    if (albumHome) positions.rememberAlbums(albumGridView);
  }

  private void switchLibraryTab(boolean albums) {
    if (selecting) return;
    rememberGallery();
    rememberAlbums();
    DiagnosticLog.event("library.tab", 0, "albums", albums);
    libraryAlbums = albums;
    if (albums) albumHome();
    else {
      albumFolder = null;
      filter = allPhotosFilter;
      rankFilter = allPhotosRankFilter;
      burstMembers = null;
      rankCache.clear();
      photos = new ArrayList<>();
      bundles = new ArrayList<>();
      gallery();
      loadIndexedPhotos();
    }
  }

  private void returnLibraryRoot() {
    switchLibraryTab(libraryAlbums);
  }

  private boolean selecting, bestOnly = true, rankingFromSelection;
  private final Set<String> selectedPhotos = new LinkedHashSet<>();
  private SelectionResult presentedSelection;
  private int rankFilter;
  private final Map<Integer, List<Integer>> photoBundles = new HashMap<>();
  private final Map<List<Integer>, Set<String>> rankCache = new HashMap<>();
  private List<Integer> selectionBurst;
  private SelectionUi.Summary selectionCount;
  private StatusView selectionRankStatus;
  private TextView selectionShareNotice;
  private boolean selectionShareNeedsReview;
  private TextView selectionTitle;
  private Button selectionShare, selectionAll, selectionSort;

  private GalleryAdapter adapter;
  private String filter = "すべて";
  private String albumFolder;
  private boolean albumHome = true, resumed;
  private final IndexRefreshRequests refreshRequests = new IndexRefreshRequests();
  final IndexUpdates indexUpdates = new IndexUpdates();
  private boolean reportedAlbums;
  private boolean mediaRefreshClosed;
  private int refreshedManualMoveItems;
  private long pendingMediaChangeSince = -1;
  private final Runnable mediaChanged = this::refreshAfterMediaChange;
  private PendingAlbum pendingAlbum;
  private final Runnable retryRemovableAlbums =
      () -> {
        if (albumRefreshActive() && libraryScreen() == LibraryScreen.ALBUMS) {
          // An expired placeholder can disappear from SQL before the provider has been retried.
          // Only read the result after that retry, including when it joins an ongoing scan.
          if (pendingAlbum != null || !refreshRequests.running()) refresh();
        }
      };
  private boolean albumForeground;

  private boolean albumRefreshActive() {
    return albumForeground && !mediaRefreshClosed;
  }

  private boolean watchingVolumes;
  private final StorageManager.StorageVolumeCallback albumVolumes =
      new StorageManager.StorageVolumeCallback() {
        @Override
        public void onStateChanged(StorageVolume volume) {
          if (albumRefreshActive() && volume.isRemovable() && !volume.isEmulated())
            queueMediaChange();
        }
      };

  private void queueMediaChange() {
    if (pendingMediaChangeSince < 0) pendingMediaChangeSince = SystemClock.uptimeMillis();
    if (!main.hasCallbacks(mediaChanged)) main.postDelayed(mediaChanged, 300);
  }

  private void refreshAfterMediaChange() {
    if (mediaRefreshClosed) return;
    var move = PhotoMoveStatus.current();
    if (!move.running()) {
      refreshedManualMoveItems = 0;
      pendingMediaChangeSince = -1;
      refresh();
      return;
    }

    var batch = move.batch();
    if (batch != null && batch.done() != refreshedManualMoveItems) {
      refreshedManualMoveItems = batch.done();
      pendingMediaChangeSince = -1;
      refresh();
    } else if (pendingMediaChangeSince >= 0
        && SystemClock.uptimeMillis() - pendingMediaChangeSince >= 2_000) {
      pendingMediaChangeSince = -1;
      refresh();
    }
    // Check durable item progress after the first MediaStore event, through batch completion.
    main.postDelayed(mediaChanged, 1_000);
  }

  private final android.database.ContentObserver mediaObserver =
      new android.database.ContentObserver(main) {
        public void onChange(boolean selfChange) {
          if (mediaRefreshClosed) return;
          DiagnosticLog.event("media.changed", 0);
          // Start from the first change. Later notifications share this pending callback.
          queueMediaChange();
        }
      };
  private volatile int generation = 0;
  private Future<?> viewing;
  private ViewerTrace viewerTrace;
  private ZoomImageView viewerTraceImage;
  private boolean detail = false;
  private boolean rankingScreen = false;
  private android.os.Parcelable rankingResultState;
  private String rankingResultFocus;
  private boolean rankingResultInputFocus, rankingResultAccessibilityFocus;
  private int rankingResultPosition, rankingResultOffset;
  private PhotoRanking ranking;
  private final Map<String, Integer> rankingMembers = new HashMap<>();
  private int index = 0;
  private PhotoRepository.Preview activePreview;
  private List<ShareTargets.Target> targets;
  private Future<?> sharing;
  private Dialog shareProgress;
  private int shareAttempt;
  private Bundle pendingRestore;
  private long burstRequest;
  private long albumRequest;
  private boolean burstStarsOnly;
  private Button shareStars;
  private boolean savingStars;

  private String generatedViewerUri;
  static final String GENERATED_IMAGE = "jp.nano.rawgallery.GENERATED_IMAGE";

  public void onCreate(Bundle state) {
    super.onCreate(state);
    indexedBurstGapMillis = savedBurstGapMillis();
    repository = new PhotoRepository(this);
    rankingStore = new RankingStore(this);
    sharePreparation = new SharePreparation(this, repository);
    shareCapacity =
        new ShareCapacityChecks(
            this,
            repository,
            () -> {
              if (isDestroyed()) return;
              if (selecting) updateSelection();
              if (capacityMenu != null && capacityMenu.isShowing())
                capacityMenu.capacity(shareCapacity.snapshot(capacityMenu.photos));
            });
    targets = ShareTargets.load(this);
    if (state != null) {
      libraryAlbums = state.getBoolean("libraryAlbums", state.getBoolean("home", true));
      allPhotosFilter = state.getString("allPhotosFilter", "すべて");
      allPhotosRankFilter = state.getInt("allPhotosRankFilter", 0);
      if (allPhotosRankFilter >= PhotoFilterSheet.RANKS.length) allPhotosRankFilter = 1;
    }
    if (state != null && !state.getBoolean("home", true)) {
      pendingRestore = state;
      albumFolder = GalleryIndex.normalizedAlbumFolder(state.getString("album"));
      filter = state.getString("camera", "すべて");
      rankFilter = state.getInt("rankFilter", 0);
      if (rankFilter >= PhotoFilterSheet.RANKS.length) rankFilter = 1;
      burstStarsOnly = state.getBoolean("burstStarsOnly");
      gallery();
      loadIndexedPhotos();
    } else albumHome();
    getContentResolver()
        .registerContentObserver(
            android.provider.MediaStore.Files.getContentUri("external"), true, mediaObserver);
    GalleryIndexJob.schedule(this);
    String permission =
        Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES
            : Manifest.permission.READ_EXTERNAL_STORAGE;
    if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        || (Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO)
                != PackageManager.PERMISSION_GRANTED)) requestPhotoAccess();
    openGeneratedImage(
        state == null
            ? getIntent().getStringExtra(GENERATED_IMAGE)
            : state.getString(GENERATED_IMAGE));
  }

  /** Only a published MediaStore image can enter the saved-result viewer. */
  private void openGeneratedImage(String value) {
    if (value == null) return;
    Uri uri = Uri.parse(value);
    String path = uri.getPath();
    if (!"content".equals(uri.getScheme())
        || !"media".equals(uri.getAuthority())
        || path == null
        || !path.matches("/(external|external_primary)/images/media/[0-9]+")) return;
    try (android.database.Cursor cursor =
        getContentResolver()
            .query(
                uri,
                new String[] {
                  android.provider.MediaStore.Images.Media.DISPLAY_NAME,
                  android.provider.MediaStore.Images.Media.SIZE,
                  android.provider.MediaStore.Images.Media.DATE_MODIFIED,
                  android.provider.MediaStore.Images.Media.DATE_TAKEN,
                  android.provider.MediaStore.Images.Media.IS_PENDING,
                  android.provider.MediaStore.Images.Media.OWNER_PACKAGE_NAME
                },
                null,
                null,
                null)) {
      if (cursor == null
          || !cursor.moveToFirst()
          || cursor.getInt(4) != 0
          || !getPackageName().equals(cursor.getString(5))) return;
      generatedViewerUri = value;
      getIntent().removeExtra(GENERATED_IMAGE);
      albumHome = false;
      libraryAlbums = false;
      pendingRestore = null;
      burstMembers = null;
      photos =
          new ArrayList<>(
              java.util.List.of(
                  new PhotoRepository.Photo(
                      uri,
                      cursor.getString(0),
                      "Nano Banana",
                      cursor.getLong(1),
                      cursor.getLong(2),
                      cursor.getLong(3))));
      bundles = new ArrayList<>();
      showPhoto(0);
    } catch (RuntimeException error) {
      android.widget.Toast.makeText(this, "生成画像を開けませんでした", android.widget.Toast.LENGTH_SHORT)
          .show();
    }
  }

  @Override
  protected void onSaveInstanceState(Bundle state) {
    super.onSaveInstanceState(state);
    rememberGallery();
    rememberAlbums();
    if (detail
        && generatedViewerUri != null
        && index >= 0
        && index < photos.size()
        && generatedViewerUri.equals(photos.get(index).uri.toString()))
      state.putString(GENERATED_IMAGE, generatedViewerUri);
    state.putBoolean("libraryAlbums", libraryAlbums);
    state.putString("allPhotosFilter", allPhotosFilter);
    state.putInt("allPhotosRankFilter", allPhotosRankFilter);
    state.putBoolean("home", albumHome);
    state.putString("album", albumFolder);
    state.putString("camera", filter);
    state.putInt("rankFilter", rankFilter);
    state.putBoolean("burstStarsOnly", burstStarsOnly);
    state.putBoolean("selecting", selecting);
    state.putBoolean("bestOnly", bestOnly);
    state.putStringArrayList("selectionKeys", selectionKeys(selectedPhotos, photos));
    List<Integer> scope = rankingFromSelection ? selectionBurst : burstMembers;
    if (scope != null) {
      ArrayList<String> members = new ArrayList<>();
      for (int member : scope) members.add(photos.get(member).uri.toString());
      state.putStringArrayList("burstKeys", selectionKeys(members, photos));
    }
  }

  private int dp(float x) {
    return Math.round(x * getResources().getDisplayMetrics().density);
  }

  private TextView label(String s, int size, int color) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setFontFeatureSettings("kern");
    return t;
  }

  private Button button(String title, Runnable click) {
    return GalleryUi.button(this, title, click);
  }

  private void dock(Button... buttons) {
    root.addView(GalleryUi.dock(this, buttons));
  }

  private LinearLayout vertical() {
    LinearLayout l = new LinearLayout(this);
    l.setOrientation(LinearLayout.VERTICAL);
    return l;
  }

  private LinearLayout row() {
    LinearLayout l = new LinearLayout(this);
    l.setGravity(Gravity.CENTER_VERTICAL);
    return l;
  }

  private Snackbar galleryWait;

  private void clearGalleryWait() {
    if (galleryWait != null) galleryWait.dismiss();
    galleryWait = null;
  }

  private void explainGalleryWait(int position, boolean mounting) {
    DiagnosticLog.event(
        mounting ? "action.grid_mount_wait" : "action.grid_group_wait", 0, "position", position);
    String text = mounting ? "SDカードを確認中です。少し待ってからもう一度お試しください" : "連写をまとめています。少し待ってからもう一度お試しください";
    if (galleryWait != null && galleryWait.isShownOrQueued()) {
      galleryWait.setText(text);
    } else {
      galleryWait = Snackbar.make(root, text, Snackbar.LENGTH_LONG);
      galleryWait.setTextMaxLines(4);
      galleryWait.show();
    }
    if (!refreshRequests.running()) refreshIndex(false);
  }

  private void base() {
    clearGalleryWait();
    finishAlbumWait(AlbumAction.LEFT);
    endViewerTrace(ViewerTrace.DETACHED);
    presentedSelection = null;
    refreshSingleBest = () -> {};
    refreshExpandedChoice = () -> {};
    expandedRankUnavailable = false;

    rankEmpty = null;
    rankFilterFailure = null;
    rankingActions.clear();
    rankingSaveStatus = null;
    selectionShareNotice = null;
    refreshShareBadges = () -> {};
    refreshShareInfo = () -> {};
    root = vertical();
    cameraImportBand = null;
    libraryTabs = null;
    root.setBackgroundColor(BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          Insets i =
              insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          v.setPadding(i.left, i.top, i.right, i.bottom);
          return insets;
        });
    setContentView(root);
    // Each rendered screen replaces this root; request the current OS insets again.
    root.requestApplyInsets();
  }

  private LibraryTabs libraryTabs;
  private boolean quickImportOpening;
  private boolean usbReceiverRegistered;
  private final BroadcastReceiver usbChanges =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
          updateCameraTab();
        }
      };

  private void addLibraryTabs(boolean albums, boolean enabled) {
    libraryTabs =
        new LibraryTabs(
            this,
            albums,
            enabled,
            this::switchLibraryTab,
            () -> startActivity(CameraImportActivity.manualImportIntent(this, false)),
            this::startCameraImportFromTab);
    root.addView(libraryTabs);
    updateCameraTab();
  }

  private void updateCameraTab() {
    if (libraryTabs == null) return;
    var device = CameraImportActivity.connected(this);
    var state = ImportProgress.INSTANCE;
    libraryTabs.setCameraState(
        device != null,
        device == null ? null : device.getProductName(),
        state.getActive(),
        state.getDone(),
        state.getTotal(),
        state.getWaiting(),
        ImportProgressPresentation.current());
  }

  private void startCameraImportFromTab() {
    if (selecting || ImportProgress.INSTANCE.getActive() || quickImportOpening) return;
    quickImportOpening = true;
    startActivity(CameraImportActivity.manualImportIntent(this, true));
  }

  private TextView cameraImportBand;
  private final Runnable refreshCameraImportBand =
      () -> {
        updateCameraTab();
        TextView band = cameraImportBand;
        if (band == null) return;
        var state = jp.nano.rawgallery.camera.ImportProgress.INSTANCE;
        String text =
            state.getActive() || state.getLastMessage() != null
                ? ImportProgressPresentation.current().text()
                : null;
        band.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (!android.text.TextUtils.equals(band.getText(), text)) band.setText(text);
      };
  private final Runnable cameraImportChanged =
      () -> {
        main.removeCallbacks(refreshCameraImportBand);
        main.post(refreshCameraImportBand);
      };

  private void gallery() {
    watchRankings();
    OperationBreadcrumbs.record(Phase.LIBRARY, Result.STARTED);
    DiagnosticLog.event("screen.gallery", burstRequest);
    rememberGallery();
    rememberAlbums();
    albumHome = false;
    if (viewing != null) viewing.cancel(true);
    detail = false;
    rankingScreen = false;
    advanceImageGeneration();
    activePreview = null;
    base();
    refreshSingleBest = this::gallery;
    subtitle = label("", 14, MUTED);
    listStatus = new StatusView(this);
    awaitingPhotoStatus = false;
    String title =
        burstMembers != null
            ? getString(R.string.burst_frame_count, burstMembers.size())
            : albumFolder == null ? "写真" : new File(albumFolder).getName();
    LinearLayout header;
    shareStars = null;
    burstTitle = null;
    if (selecting) {
      if (burstMembers != null) bestOnly = false;
      selectionAll = LibraryUi.text(this, "表示分を選択", this::toggleVisibleSelection);
      header = LibraryUi.toolbar(this, "写真を選択", selectionAll);
      selectionTitle = (TextView) header.getChildAt(0);
      selectionTitle.setTextSize(20);
      header.addView(LibraryUi.icon(this, R.drawable.ic_close, "選択を終了", this::endSelection), 0);
    } else if (burstMembers != null) {
      header =
          LibraryUi.toolbar(
              this,
              title,
              LibraryUi.text(this, "複数選択", this::beginSelection),
              LibraryUi.icon(this, R.drawable.ic_more, "その他", this::photoMenu));
      burstTitle = (TextView) header.getChildAt(0);
      burstTitle.setTextSize(20);
      header.addView(LibraryUi.icon(this, R.drawable.ic_back, "戻る", this::onBackPressed), 0);
      selectionTitle = null;
    } else {
      header =
          LibraryUi.toolbar(
              this,
              title,
              LibraryUi.text(this, "選択", this::beginSelection),
              LibraryUi.icon(this, R.drawable.ic_filter, "絞り込み", this::chooseFilter),
              LibraryUi.icon(this, R.drawable.ic_settings, "設定とその他", this::libraryMenu));
      selectionTitle = null;
    }
    root.addView(header);
    if (!selecting) root.addView(LibraryUi.metadata(this, subtitle, listStatus));
    if (burstMembers != null && !selecting) {
      LinearLayout actions = row();
      actions.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
      actions.addView(
          LibraryUi.text(
              this,
              burstStarsOnly ? "すべて表示" : "セレクトのみ",
              () -> {
                burstStarsOnly = !burstStarsOnly;
                gallery();
              }));
      shareStars = LibraryUi.text(this, "セレクトを共有", this::shareBurstStars);
      actions.addView(shareStars);
      actions.setTag("burst-filter");
      root.addView(actions);
    }
    if (burstMembers == null && (rankFilter != 0 || !filter.equals("すべて"))) {
      String condition =
          (rankFilter == 0 ? "" : PhotoFilterSheet.RANKS[rankFilter])
              + (rankFilter != 0 && !filter.equals("すべて") ? " · " : "")
              + (filter.equals("すべて") ? "" : filter);
      if (selecting) {
        TextView applied = PhotoListUi.text(this, "絞り込み：" + condition, 13, 20, MUTED);
        applied.setTag("photo-filter-condition");
        applied.setPadding(dp(20), 0, dp(16), dp(8));
        applied.setContentDescription("適用中の絞り込み：" + condition + "。選択を終了すると変更できます");
        root.addView(applied);
      } else {
        Button clear = LibraryUi.text(this, condition + "  ×", () -> applyPhotoFilter("すべて", 0));
        clear.setContentDescription("絞り込みを解除：" + condition);
        clear.setTag("photo-filter-condition");
        root.addView(clear);
      }
    }
    if (!selecting && burstMembers == null) {
      cameraImportBand = label("", 14, TEXT);
      cameraImportBand.setPadding(dp(20), dp(8), dp(20), dp(8));
      cameraImportBand.setMinHeight(dp(48));
      cameraImportBand.setGravity(Gravity.CENTER_VERTICAL);
      cameraImportBand.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
      cameraImportBand.setOnClickListener(
          v -> startActivity(CameraImportActivity.showProgressIntent(this)));
      root.addView(cameraImportBand);
      refreshCameraImportBand.run();
      root.addView(new StagedTransferStatusView(this, true));
    }
    collectListHeader();
    body = vertical();
    root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
    grid = new ScrollingGrid(this);
    observeScrollStops(grid, 1);
    grid.setVerticalScrollBarEnabled(false);
    grid.addHeaderView(listHeader, null, false);
    grid.setNumColumns(3);
    grid.setHorizontalSpacing(dp(2));
    grid.setVerticalSpacing(dp(2));
    grid.setPadding(0, 0, 0, 0);
    grid.setClipToPadding(false);
    displayed = new ArrayList<>();
    rebuildDisplayed();
    adapter = new GalleryAdapter();
    if (burstMembers != null && !selecting) grid.onCellDoubleClick(this::toggleStar);
    grid.setCells(adapter);
    positions.bind(albumFolder, filter, rankFilter, burstMembers);
    positions.restore(grid, photos, displayed);
    grid.onCellClick(
        (p, v, pos, id) -> {
          if (remounting(pos) || !requireCurrentBurstGrouping(pos)) return;
          if (selecting) {
            root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            toggleSelection(pos);
            return;
          }
          GalleryUi.feedback(v);
          DiagnosticLog.event("action.grid", 0, "position", pos);
          List<Integer> members = displayed.get(pos);
          if (members.size() > 1) {
            burstRequest = DiagnosticLog.id();
            DiagnosticLog.event("burst.open", burstRequest, "count", members.size());
            burstMembers = new ArrayList<>(members);
            burstStarsOnly = false;
            gallery();
          } else showPhoto(members.get(0), false, ViewerTrace.GRID);
        });
    // The grid is rebuilt by this listener, so emit before detaching it.
    grid.setHapticFeedbackEnabled(false);
    grid.onCellLongClick(
        (parent, view, pos, id) -> {
          if (remounting(pos)) return true;
          if (photos.get(displayed.get(pos).get(0)).isVideo()) {
            feedback(StatusView.Symbol.PAUSED, "動画はタップして再生できます", null, "");
            return true;
          }
          if (!requireCurrentBurstGrouping(pos)) return true;
          root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
          if (!selecting) {
            selecting = true;
            bestOnly = burstMembers == null;
            selectedPhotos.clear();
          }
          toggleSelection(pos);
          gallery();
          return true;
        });
    FrameLayout gridFrame = new FrameLayout(this);
    gridFrame.addView(grid, new FrameLayout.LayoutParams(-1, -1));
    rankEmpty = status(StatusView.Symbol.EMPTY, "", "表示する写真がありません");
    FrameLayout emptyState = new FrameLayout(this);
    emptyState.addView(rankEmpty, new FrameLayout.LayoutParams(-1, -1));
    updateRankEmpty(displayedRanks);
    gridFrame.addView(emptyState, new FrameLayout.LayoutParams(-1, -1));
    grid.setEmptyView(emptyState);
    body.addView(gridFrame, new LinearLayout.LayoutParams(-1, -1));
    int controlsStart = root.getChildCount();
    if (selecting) {
      selectionControls();
      SelectionUi.finishFooter(
          root,
          controlsStart,
          burstMembers == null
              ? null
              : () -> header.getMeasuredHeight() + dp(PHOTO_TILE_HEIGHT_DP));
    }
    if (albumFolder == null && burstMembers == null && !selecting) addLibraryTabs(false, true);
    if (selecting) updateSelection();
    else if (!photos.isEmpty()) updateCount();
    applyPendingIndexUpdate();
  }

  private void photoMenu() {
    DiagnosticLog.event("screen.photoMenu", 0);
    MoreMenuUi.show(
        this,
        "その他",
        new String[] {"カメラで絞り込み", "設定とその他"},
        (d, which) -> {
          if (which == 0 && !selecting) chooseFilter();
          else if (which == 0)
            feedback(
                StatusView.Symbol.PAUSED, "選択を終了してからカメラを変更してください", this::endSelection, "選択を終了");
          else galleryMenu();
        });
  }

  private void observeScrollStops(ScrollingGrid grid, int surface) {
    var observer = new ScrollStops(grid, surface);
    grid.setOnScrollListener(observer);
    grid.addOnAttachStateChangeListener(observer);
  }

  private final class ScrollStops
      implements AbsListView.OnScrollListener, View.OnAttachStateChangeListener {
    private final ScrollingGrid grid;
    private final int surface;
    private int state = SCROLL_STATE_IDLE;
    private long stop, gridId;
    private DiagnosticLog.Recorder recorder;

    ScrollStops(ScrollingGrid grid, int surface) {
      this.grid = grid;
      this.surface = surface;
    }

    @Override
    public void onScrollStateChanged(AbsListView view, int next) {
      grid.scrolling(next != SCROLL_STATE_IDLE);
      int previous = state;
      state = next;
      var active = DiagnosticLog.currentRecorder();
      long changedNs = active == null ? 0 : SystemClock.elapsedRealtimeNanos();
      if (next != SCROLL_STATE_IDLE) {
        if (previous == SCROLL_STATE_IDLE && active != null) {
          if (gridId == 0) gridId = DiagnosticLog.id();
          DiagnosticLog.event(active, "scroll.motion", gridId, "motion_ns", changedNs);
        }
        end(1, changedNs);
        return;
      }
      if (previous != SCROLL_STATE_TOUCH_SCROLL && previous != SCROLL_STATE_FLING) return;
      if (active == null || !grid.isAttachedToWindow()) return;
      if (gridId == 0) gridId = DiagnosticLog.id();
      var cells = new ArrayList<VisibleRequest>();
      int headers = grid.getHeaderViewsCount();
      int first = grid.getFirstVisiblePosition();
      Rect viewport = new Rect();
      if (grid.getGlobalVisibleRect(viewport)) {
        Rect bounds = new Rect();
        for (int row = 0; row < grid.getChildCount(); row++) {
          int position = first + row - headers;
          if (position < 0 || !(grid.getChildAt(row) instanceof ViewGroup children)) continue;
          int columns = children.getChildCount();
          for (int col = 0; col < columns; col++) {
            View cell = children.getChildAt(col);
            if (!(cell instanceof ViewGroup group)
                || group.getChildCount() == 0
                || !(group.getChildAt(0) instanceof DiagnosticImageView image)
                || !image.isShown()
                || !image.isAttachedToWindow()
                || !image.getGlobalVisibleRect(bounds)
                || !Rect.intersects(viewport, bounds)) continue;
            long request = image.getTag() instanceof ImageLoad load ? load.request : 0;
            cells.add(new VisibleRequest(position * columns + col, request));
          }
        }
      }
      recorder = active;
      stop = DiagnosticLog.id();
      DiagnosticLog.event(
          active,
          "scroll.stop",
          stop,
          "stop_ns",
          changedNs,
          "grid",
          gridId,
          "surface",
          surface,
          "generation",
          generation,
          "count",
          cells.size());
      for (VisibleRequest cell : cells)
        DiagnosticLog.event(
            active,
            "scroll.cell",
            stop,
            "position",
            cell.position(),
            "image_request",
            cell.request());
    }

    @Override
    public void onScroll(AbsListView view, int first, int visible, int total) {}

    @Override
    public void onViewAttachedToWindow(View view) {}

    @Override
    public void onViewDetachedFromWindow(View view) {
      state = SCROLL_STATE_IDLE;
      end(2, SystemClock.elapsedRealtimeNanos());
    }

    private void end(int reason, long ns) {
      if (stop == 0) return;
      DiagnosticLog.event(recorder, "scroll.end", stop, "reason_code", reason, "end_ns", ns);
      stop = 0;
      recorder = null;
    }
  }

  private record VisibleRequest(int position, long request) {}

  private boolean retryGridAfterMount, retryCoversAfterMount;

  private static final class ImageLoad {
    volatile boolean cancelled, complete;
    boolean bitmapShown, relocationProvisional;
    final long request;
    final PhotoRepository.Photo photo;
    final String key;
    CancellationSignal providerCancellation;
    BooleanSupplier removeQueued;

    ImageLoad(long request, PhotoRepository.Photo photo, String key) {
      this.request = request;
      this.photo = photo;
      this.key = key;
    }
  }

  private int advanceImageGeneration() {
    generation++;
    relocatedThumbnails = Map.of();
    for (ImageLoad load : List.copyOf(scrollingThumbnails)) cancelImageLoad(load);
    return generation;
  }

  private void cancelImageLoad(ImageLoad load) {
    if (load.cancelled) return;
    load.cancelled = true;
    if (!scrollingThumbnails.remove(load)) return;
    boolean removed = load.removeQueued != null && load.removeQueued.getAsBoolean();
    if (removed && DiagnosticLog.currentRecorder() != null)
      DiagnosticLog.event("image.discard", load.request);
    load.removeQueued = null;
    var recording = DiagnosticLog.currentRecorder();
    long signalNs = recording == null ? 0 : SystemClock.elapsedRealtimeNanos();
    load.providerCancellation.cancel();
    DiagnosticLog.event(
        recording,
        "scroll.cancel",
        load.request,
        "signal_ns",
        signalNs,
        "queue_removed",
        removed ? 1 : 0);
  }

  private void finishScrollingThumbnail(ImageLoad load) {
    scrollingThumbnails.remove(load);
    load.removeQueued = null;
  }

  private String imageKey(PhotoRepository.Photo photo, int edge) {
    return PreviewPlaceholders.key(photo) + ":" + edge;
  }

  private void previewInto(ImageView image, PhotoRepository.Photo photo, int size) {
    previewInto(image, photo, size, success -> {});
  }

  private void previewInto(
      ImageView image,
      PhotoRepository.Photo photo,
      int size,
      java.util.function.Consumer<Boolean> complete) {
    previewInto(image, photo, size, complete, false, false);
  }

  private void scrollingThumbnailInto(
      ImageView image,
      PhotoRepository.Photo photo,
      int size,
      java.util.function.Consumer<Boolean> complete) {
    previewInto(image, photo, size, complete, true, false);
  }

  private void previewInto(
      ImageView image,
      PhotoRepository.Photo photo,
      int size,
      java.util.function.Consumer<Boolean> complete,
      boolean scrollingThumbnail,
      boolean burst) {
    boolean selectedFrame = burst && size > 600 && !photo.isVideo();
    long request = DiagnosticLog.id();
    if (DiagnosticLog.currentRecorder() != null) {
      DiagnosticLog.event(
          "image.request",
          request,
          "burst",
          burstRequest,
          "strip_index",
          burst && image instanceof DiagnosticImageView cell ? cell.stripIndex : -1,
          "selection",
          burst && image instanceof DiagnosticImageView target ? target.selectionVersion() : 0,
          "album_request",
          scrollingThumbnail && !albumHome && albumFolder != null ? albumRequest : 0,
          "photo",
          DiagnosticLog.photo(photo.uri),
          "size",
          size,
          "scrolling",
          scrollingThumbnail ? 1 : 0,
          "format",
          photo.isVideo() ? "VIDEO" : photo.isJpeg() ? "JPEG" : "RAW");
    }
    String key = imageKey(photo, size);
    Bitmap shown = null, interim = null;
    if (image.getTag() instanceof ImageLoad old) {
      if (old.key.equals(key)
          && image.getDrawable() instanceof android.graphics.drawable.BitmapDrawable drawable) {
        if (old.bitmapShown) shown = drawable.getBitmap();
        if (old.relocationProvisional) interim = drawable.getBitmap();
      }
      cancelImageLoad(old);
    }
    long mountAtLoad = scrollingThumbnail ? GalleryRemount.state.stableGeneration() : -1;
    ImageLoad load = new ImageLoad(request, photo, key);
    image.setTag(load);
    if (image instanceof DiagnosticImageView diagnosticImage) {
      var sdObservation =
          !scrollingThumbnail || detail
              ? null
              : albumHome ? SdImportLatency.observeCover(photo) : SdImportLatency.observe(photo);
      diagnosticImage.loadingObserved(request, scrollingThumbnail, sdObservation);
    }
    int token = generation;
    java.util.function.BooleanSupplier cancelled = () -> load.cancelled || token != generation;
    Bitmap cached = shown == null ? thumbs.get(key) : shown;
    if (DiagnosticLog.currentRecorder() != null)
      DiagnosticLog.event("image.memory", request, "hit", cached != null);
    if (cached != null) {
      load.complete = true;
      load.bitmapShown = true;
      if (image instanceof DiagnosticImageView) ((DiagnosticImageView) image).bound(request);
      if (shown == null) image.setImageBitmap(cached);
      image.setStateDescription("表示済み");
      if (DiagnosticLog.currentRecorder() != null) DiagnosticLog.event("image.bind", request);
      complete.accept(true);
      return;
    }
    Bitmap relocation =
        interim == null && scrollingThumbnail ? relocatedThumbnails.get(key) : interim;
    load.relocationProvisional = relocation != null;
    if (interim == null) image.setImageDrawable(null);
    Bitmap provisional = relocation;
    if (provisional == null && size > 600) provisional = thumbs.get(imageKey(photo, 400));
    if (provisional == null && size > 600) provisional = thumbs.get(imageKey(photo, 600));
    if (provisional == null && selectedFrame) provisional = thumbs.get(imageKey(photo, 200));
    if (provisional != null) {
      if (interim == null) image.setImageBitmap(provisional);
      if (DiagnosticLog.currentRecorder() != null)
        DiagnosticLog.event(
            "image.provisional", request, "kind", relocation == null ? "thumbnail" : "move");
    } else if (size >= 400 && size <= 600) {
      PreviewPlaceholders.get(this)
          .load(
              photo,
              () -> !cancelled.getAsBoolean() && !load.complete,
              bitmap -> {
                image.setImageBitmap(bitmap);
                image.setStateDescription("読み込み中");
                if (DiagnosticLog.currentRecorder() != null)
                  DiagnosticLog.event("image.placeholder", request);
              });
    }
    long cacheEpoch;
    synchronized (thumbs) {
      cacheEpoch = thumbCacheEpoch;
    }
    if (scrollingThumbnail) load.providerCancellation = new CancellationSignal();
    java.util.function.Consumer<PhotoRepository.ImportedThumbnail> display =
        prepared -> {
          if (cancelled.getAsBoolean()) {
            if (prepared != null) prepared.bitmap().recycle();
            if (DiagnosticLog.currentRecorder() != null)
              DiagnosticLog.event("image.discard", request);
            return;
          }
          try {
            var tile =
                prepared != null || !scrollingThumbnail
                    ? prepared
                    : repository.gridImage(photo, size, cancelled, load.providerCancellation);
            PhotoMove.StagedRead proof = tile == null ? null : tile.proof();
            Bitmap bitmap;
            if (tile != null) bitmap = tile.bitmap();
            else if (selectedFrame) bitmap = repository.viewerImage(photo, cancelled).bitmap();
            else if (burst) bitmap = burstThumbnail(photo, size, cancelled);
            else if (size <= 600 || photo.isVideo())
              bitmap = repository.thumbnailForDisplay(photo, size, cancelled);
            else bitmap = PhotoRepository.bitmapBounded(repository.preview(photo, cancelled), size);
            if (cancelled.getAsBoolean()) {
              bitmap.recycle();
              if (DiagnosticLog.currentRecorder() != null) {
                DiagnosticLog.event("image.discard", request);
                if (scrollingThumbnail)
                  DiagnosticLog.event("scroll.discard", request, "reason_code", 1);
              }
              return;
            }
            if (!scrollingThumbnail) cacheThumbnail(key, cacheEpoch, bitmap);
            if (DiagnosticLog.currentRecorder() != null) DiagnosticLog.event("image.post", request);
            boolean posted =
                main.post(
                    () -> {
                      if (scrollingThumbnail) finishScrollingThumbnail(load);
                      if (!isDestroyed() && !cancelled.getAsBoolean() && image.getTag() == load) {
                        load.complete = true;
                        load.bitmapShown = tile == null || tile.reusable();
                        load.relocationProvisional = false;
                        if (scrollingThumbnail && load.bitmapShown) {
                          if (proof != null) thumbnailProofs.put(bitmap, proof);
                          cacheThumbnail(key, cacheEpoch, bitmap);
                          PreviewPlaceholders.get(this).remember(photo, bitmap);
                        }
                        if (image instanceof DiagnosticImageView)
                          ((DiagnosticImageView) image).bound(request);
                        image.setImageBitmap(bitmap);
                        image.setStateDescription("表示済み");
                        if (DiagnosticLog.currentRecorder() != null)
                          DiagnosticLog.event("image.bind", request);
                        complete.accept(true);
                      } else {
                        if (scrollingThumbnail) bitmap.recycle();
                        if (DiagnosticLog.currentRecorder() != null) {
                          DiagnosticLog.event("image.discard", request);
                          if (scrollingThumbnail)
                            DiagnosticLog.event("scroll.discard", request, "reason_code", 2);
                        }
                      }
                    });
            if (!scrollingThumbnail) PreviewPlaceholders.get(this).remember(photo, bitmap);
            else if (!posted) {
              bitmap.recycle();
              if (DiagnosticLog.currentRecorder() != null) {
                DiagnosticLog.event("image.discard", request);
                DiagnosticLog.event("scroll.discard", request, "reason_code", 3);
              }
            }
          } catch (Exception e) {
            if (cancelled.getAsBoolean()) {
              if (DiagnosticLog.currentRecorder() != null)
                DiagnosticLog.event("image.discard", request);
              return;
            }
            if (DiagnosticLog.currentRecorder() != null)
              DiagnosticLog.event("image.fail", request, "error", e.getClass().getSimpleName());
            main.post(
                () -> {
                  if (scrollingThumbnail) finishScrollingThumbnail(load);
                  if (!isDestroyed() && !cancelled.getAsBoolean() && image.getTag() == load) {
                    load.complete = true;
                    if (load.relocationProvisional) {
                      load.relocationProvisional = false;
                      if (relocatedThumbnails.containsKey(key)) relocatedThumbnails.remove(key);
                      image.setImageDrawable(null);
                    }
                    if (scrollingThumbnail && GalleryRemount.volume(photo.uri) != null) {
                      long stable = GalleryRemount.state.stableGeneration();
                      if (stable < 0) {
                        if (albumHome) retryCoversAfterMount = true;
                        else retryGridAfterMount = true;
                      } else if (stable != mountAtLoad) {
                        // The remount already published while this request was running.
                        scrollingThumbnailInto(image, photo, size, complete);
                        return;
                      }
                    }
                    image.setStateDescription("読み込めませんでした");
                    image.setContentDescription(photo.name + "、プレビューを読み込めませんでした");
                    OperationBreadcrumbs.record(Phase.GRID_PREVIEW, Result.FAILED);
                    if (DiagnosticLog.currentRecorder() != null)
                      DiagnosticLog.event("image.failure_applied", request);
                    complete.accept(false);
                  } else if (DiagnosticLog.currentRecorder() != null) {
                    DiagnosticLog.event("image.discard", request);
                  }
                });
          }
        };
    Runnable work = () -> display.accept(null);
    long previous = DiagnosticLog.use(request);
    try {
      if (scrollingThumbnail) {
        scrollingThumbnails.add(load);
        try {
          load.removeQueued = queueScrollingThumbnail(load, size, cancelled, display, work);
        } catch (RejectedExecutionException rejected) {
          finishScrollingThumbnail(load);
          throw rejected;
        }
      } else if (selectedFrame) burstFrames.execute(work);
      else images.execute(work);
    } finally {
      DiagnosticLog.use(previous);
    }
  }

  private Bitmap burstThumbnail(PhotoRepository.Photo photo, int edge, BooleanSupplier cancelled)
      throws java.io.IOException {
    // Never retain a large bitmap for every strip cell. Cancellation owns only the scaled copy.
    for (int size : new int[] {400, 600, 1600}) {
      Bitmap source = thumbs.get(imageKey(photo, size));
      if (source == null) continue;
      int w = source.getWidth(), h = source.getHeight();
      if (Math.max(w, h) <= edge) continue;
      float scale = (float) edge / Math.max(w, h);
      return Bitmap.createScaledBitmap(
          source, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
    }
    return repository.thumbnailForDisplay(photo, edge, cancelled);
  }

  private BooleanSupplier queueScrollingThumbnail(
      ImageLoad load,
      int size,
      BooleanSupplier cancelled,
      java.util.function.Consumer<PhotoRepository.ImportedThumbnail> display,
      Runnable ordinary) {
    if (!repository.hasRecentImportPreview(load.photo)) return images.executeRemovable(ordinary);
    return importedTiles.executeRemovable(
        () -> {
          if (cancelled.getAsBoolean()) return;
          try {
            var prepared =
                repository.importedThumbnailForDisplay(
                    load.photo, size, cancelled, load.providerCancellation);
            if (prepared != null) {
              display.accept(prepared);
              return;
            }
          } catch (IOException | RuntimeException unavailable) {
            // An outdated or evicted preview can still be loaded through its original.
          }
          main.post(
              () -> {
                if (cancelled.getAsBoolean() || isDestroyed()) return;
                long parent = DiagnosticLog.use(load.request);
                try {
                  load.removeQueued = images.executeRemovable(ordinary);
                } finally {
                  DiagnosticLog.use(parent);
                }
              });
        });
  }

  private void cacheThumbnail(String key, long cacheEpoch, Bitmap bitmap) {
    synchronized (thumbs) {
      if (cacheEpoch == thumbCacheEpoch) thumbs.put(key, bitmap);
    }
  }

  private record VisibleThumbnail(
      Uri location,
      MediaRevision revision,
      Bitmap image,
      PhotoMove.StagedRead proof,
      boolean provisional) {}

  private Map<String, VisibleThumbnail> visibleThumbnails(ScrollingGrid shown) {
    Map<String, VisibleThumbnail> thumbnails = new HashMap<>();
    if (shown != null && shown.isAttachedToWindow()) collectVisibleThumbnails(shown, thumbnails);
    return thumbnails;
  }

  private void collectVisibleThumbnails(View view, Map<String, VisibleThumbnail> thumbnails) {
    if (view instanceof ImageView image
        && image.getTag() instanceof ImageLoad load
        && image.getDrawable() instanceof android.graphics.drawable.BitmapDrawable drawable
        && view.getLocalVisibleRect(new Rect())) {
      var identity = load.photo.movedIdentity;
      Bitmap bitmap = drawable.getBitmap();
      var proof = thumbnailProofs.get(bitmap);
      if (identity == null && proof != null) identity = EarlyGallery.movedSource(load.photo);
      if (identity != null && proof != null)
        thumbnails.put(
            identity.archiveKey(),
            new VisibleThumbnail(
                load.photo.uri,
                load.photo.mediaRevision,
                bitmap,
                proof,
                load.relocationProvisional));
    } else if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++)
        collectVisibleThumbnails(group.getChildAt(i), thumbnails);
    }
  }

  private Map<String, Bitmap> verifiedRelocatedThumbnails(
      Map<String, VisibleThumbnail> visible, Iterable<PhotoRepository.Photo> incoming, int edge) {
    if (visible.isEmpty()) return Map.of();
    Map<String, Bitmap> replacements = new HashMap<>();
    for (PhotoRepository.Photo photo : incoming) {
      if (photo.movedIdentity == null || photo.mediaRevision == null) continue;
      VisibleThumbnail prior = visible.get(photo.movedIdentity.archiveKey());
      if (prior == null) continue;
      if (prior.location().equals(photo.uri)
          && (!prior.provisional() || !photo.mediaRevision.equals(prior.revision()))) continue;
      try {
        var destination = repository.readProof(photo);
        if (!verifiedRelocation(prior.proof(), destination, photo.mediaRevision)) continue;
        if (!"media".equals(photo.uri.getAuthority())) {
          if (!photo.uri.equals(destination.document())) continue;
          repository.verifyStagedThumbnailDocument(destination);
        }
        replacements.put(imageKey(photo, edge), prior.image());
      } catch (IOException | RuntimeException ignored) {
        // If the move cannot be verified, bind the destination normally.
      }
    }
    return replacements;
  }

  static boolean verifiedRelocation(
      PhotoMove.StagedRead previous, PhotoMove.StagedRead next, MediaRevision revision) {
    return next != null
        && next.reason() == PhotoMoveState.FailureReason.TARGET_PIN
        && revision.canonical().equals(next.canonical())
        && revision.epoch().equals(next.epoch())
        && revision.added() == next.added()
        && revision.modified() == next.modified()
        && previous.bytes() == next.bytes()
        && previous.sha().equals(next.sha());
  }

  private static boolean rankingAccepted(RankingStore.WriteResult result, Throwable error) {
    return error == null
        && result != null
        && (result.outcome() == RankingStore.Outcome.SAVED
            || result.outcome() == RankingStore.Outcome.UNCHANGED);
  }

  private static boolean rankingReadConflict(RankingStore.WriteResult result) {
    return result != null
        && (result.outcome() == RankingStore.Outcome.CONFLICT
            || result.outcome() == RankingStore.Outcome.READ_FAILED);
  }

  private void rankChangedFeedback() {
    feedback(StatusView.Symbol.PAUSED, "セレクトが変わりました。確認してからもう一度操作してください", null, "");
  }

  private static void rankingFrame(View view, String event, long request) {
    view.getViewTreeObserver()
        .addOnPreDrawListener(
            new ViewTreeObserver.OnPreDrawListener() {
              @Override
              public boolean onPreDraw() {
                view.getViewTreeObserver().removeOnPreDrawListener(this);
                if (view.isHardwareAccelerated())
                  view.getViewTreeObserver()
                      .registerFrameCommitCallback(() -> DiagnosticLog.event(event, request));
                return true;
              }
            });
    view.invalidate();
  }

  private Set<String> stars(RankingStore.Snapshot snapshot, List<Integer> group)
      throws IOException {
    if (snapshot.phase() != RankingStore.Phase.READY)
      throw new IOException("Selection unavailable");
    if (group.size() == 1) {
      String id = photos.get(group.get(0)).selectionId();
      return snapshot.selected(id) ? Set.of(id) : Set.of();
    }
    if (snapshot != cachedRanks) {
      rankCache.clear();
      cachedRanks = snapshot;
    }
    Set<String> selected = rankCache.get(group);
    if (selected == null) {
      List<String> ids = new ArrayList<>();
      for (int member : group) ids.add(photos.get(member).selectionId());
      selected = snapshot.selected(ids);
      rankCache.put(List.copyOf(group), selected);
    }
    return selected;
  }

  private RankingStore.Burst rankingBasis(RankingStore.Snapshot snapshot, List<Integer> members)
      throws IOException {
    List<String> ids = new ArrayList<>();
    for (int i : members) ids.add(photos.get(i).selectionId());
    return snapshot.burst(ids);
  }

  private void watchRankings() {
    if (!rankingForeground || watchedRankingStore == rankingStore || rankingStore == null) return;
    stopWatchingRankings();
    RankingStore owner = rankingStore;
    watchedRankingStore = owner;
    rankingSubscription = owner.observe(main::post, () -> rankingsPublished(owner));
  }

  private void stopWatchingRankings() {
    if (rankingSubscription != null) rankingSubscription.close();
    rankingSubscription = null;
    watchedRankingStore = null;
  }

  private List<List<Integer>> importedGroups;

  private void importLegacyStars() {
    RankingStore owner = rankingStore;
    if (bundles == importedGroups
        || bundles.isEmpty()
        || owner.snapshot().phase() != RankingStore.Phase.READY) return;
    List<PhotoRepository.Photo> source = photos;
    List<List<Integer>> groups = bundles;
    importedGroups = groups;
    scans.execute(
        () -> {
          List<List<String>> bursts = new ArrayList<>();
          for (List<Integer> group : groups) {
            if (group.size() < 2) continue;
            try {
              List<String> ids = new ArrayList<>();
              for (int i : group) ids.add(source.get(i).selectionId());
              bursts.add(ids);
            } catch (IOException failure) {
              DiagnosticLog.event("selection.legacy.keyFailed", 0);
            }
          }
          if (!bursts.isEmpty())
            owner
                .submitLegacySelections(bursts)
                .whenCompleteAsync(
                    (result, error) -> {
                      if (!rankingAccepted(result, error)) {
                        if (importedGroups == groups) importedGroups = null;
                        DiagnosticLog.event("selection.legacy.failed", 0);
                      }
                    },
                    main::post);
        });
  }

  private void rankingsPublished(RankingStore owner) {
    if (!rankingForeground
        || isDestroyed()
        || owner != watchedRankingStore
        || owner != rankingStore) return;
    RankingStore.Snapshot snapshot = owner.snapshot();
    if (snapshot == observedRanks) return;
    observedRanks = snapshot;
    importLegacyStars();
    rankCache.clear();
    presentedSelection = null;
    if (rankFilterSheet != null && rankFilterSheet.isShowing()) rankFilterSheet.refreshCount();
    if (rankingScreen) refreshComparison(snapshot);
    else if (detail && returnToRanking) refreshExpandedComparison(snapshot, false);
    else if (detail) refreshSingleBest.run();
    else if (!albumHome) {
      if (grid != null && adapter != null) {
        GalleryPosition position = GalleryPosition.capture(grid, photos, displayed);
        rebuildDisplayed();
        updateRankEmpty(displayedRanks);
        adapter.notifyDataSetChanged();
        if (position != null && !displayed.isEmpty()) position.restore(grid, photos, displayed);
        if (selecting) updateSelection();
        else if (!photos.isEmpty()) updateCount();
      }
    }
  }

  private void reportUnreadableRanking(RankingStore.Snapshot snapshot, Runnable retry) {
    if (snapshot.phase() == RankingStore.Phase.PENDING) {
      feedback(StatusView.Symbol.RUNNING, "セレクトを読み込んでいます", null, "");
    } else {
      feedback(
          StatusView.Symbol.FAILED,
          "セレクトを読み込めませんでした",
          () -> {
            rankingStore.retryLoad();
            if (rankingStore.snapshot().phase() == RankingStore.Phase.READY) retry.run();
          },
          "再試行");
    }
  }

  private void updateRankEmpty(RankingStore.Snapshot snapshot) {
    if (rankEmpty == null) return;
    if (rankFilterFailure != null) rankFilterFailure.setVisibility(View.GONE);
    if (activeFilter() != 0 && snapshot.phase() == RankingStore.Phase.PENDING) {
      rankEmpty.begin("セレクトを読み込んでいます");
    } else if (activeFilter() != 0
        && (snapshot.phase() == RankingStore.Phase.FAILED || rankFilterReadFailed)) {
      rankEmpty.clear();
      if (rankFilterFailure == null) {
        rankFilterFailure = vertical();
        rankFilterFailure.setGravity(Gravity.CENTER_HORIZONTAL);
        rankFilterFailure.setPadding(dp(24), 0, dp(24), 0);
        TextView message = label("セレクトを読み込めませんでした", 14, TEXT);
        message.setGravity(Gravity.CENTER);
        message.setTag("catalog-ranking-failure");
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        rankFilterFailure.addView(message, new LinearLayout.LayoutParams(-1, -2));
        Button retry =
            LibraryUi.text(
                this,
                "セレクトを読み直す",
                () -> {
                  rankingStore.retryLoad();
                  if (rankingStore.snapshot().phase() == RankingStore.Phase.READY) gallery();
                });
        retry.setTag("catalog-ranking-retry");
        rankFilterFailure.addView(retry, new LinearLayout.LayoutParams(-2, -2));
        ((FrameLayout) rankEmpty.getParent())
            .addView(rankFilterFailure, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
      }
      rankFilterFailure.setVisibility(View.VISIBLE);
    } else rankEmpty.show(StatusView.Symbol.EMPTY, "", "表示する写真がありません", null, "");
  }

  private SelectionResult selectionResult() {
    if (presentedSelection == null
        || !presentedSelection.matchesSelection(photos, bundles, selectedPhotos, bestOnly)
        || presentedSelection.ranks != rankingStore.snapshot())
      presentedSelection =
          new SelectionResult(
              photos, bundles, selectedPhotos, bestOnly, rankingStore.snapshot(), this::stars);
    return presentedSelection;
  }

  private boolean isCurrentSelection(SelectionResult result) {
    if (!result.matchesSelection(photos, bundles, selectedPhotos, bestOnly) || result.retryRanking)
      return false;
    if (result.ranks == rankingStore.snapshot()) return true;
    SelectionResult current = selectionResult();
    return current.sameTargets(result) && current.ranks == rankingStore.snapshot();
  }

  private void showChangedShareSource() {
    shareDialog =
        new GalleryUi.Sheet(this)
            .setTitle("共有を中止しました")
            .setMessage(new ShareSourceRevision.Changed().getMessage())
            .setPositiveButton(
                "一覧を更新",
                (dialog, which) -> {
                  if (selecting) endSelection();
                  refreshIndex(true);
                })
            .setNegativeButton("キャンセル", null)
            .show();
  }

  private void shareSelectionChanged() {
    if (!selecting) {
      feedback(StatusView.Symbol.PAUSED, "共有する写真が変わりました。セレクトを確認してください", null, "");
      return;
    }
    if (selectionShareNotice == null) return;
    showShareSelectionNotice(true);
    updateSelection();
  }

  private void showShareSelectionNotice(boolean changed) {
    selectionShareNeedsReview = changed;
    if (selectionShareNotice != null) {
      selectionShareNotice.setVisibility(changed ? View.VISIBLE : View.GONE);
    }
  }

  private boolean tileSelected(List<Integer> members) {
    for (int member : members)
      if (!selectedPhotos.contains(photos.get(member).uri.toString())) return false;
    return !members.isEmpty();
  }

  private boolean remounting(int pos) {
    for (int member : displayed.get(pos)) {
      if (GalleryRemount.pending(photos.get(member).uri)) {
        explainGalleryWait(pos, true);
        return true;
      }
    }
    return false;
  }

  private void toggleSelection(int pos) {
    showShareSelectionNotice(false);
    List<Integer> members = displayed.get(pos);
    if (photos.get(members.get(0)).isVideo()) {
      feedback(StatusView.Symbol.PAUSED, "動画は写真の選択対象外です", null, "");
      return;
    }
    boolean remove = tileSelected(members);
    for (int member : members) {
      String key = photos.get(member).uri.toString();
      if (remove) selectedPhotos.remove(key);
      else selectedPhotos.add(key);
    }
    adapter.notifyDataSetChanged();
    updateSelection();
  }

  private boolean allVisibleSelected() {
    if (displayed.isEmpty()) return false;
    boolean hasPhotos = false;
    for (List<Integer> members : displayed) {
      if (photos.get(members.get(0)).isVideo()) continue;
      hasPhotos = true;
      if (!tileSelected(members)) return false;
    }
    return hasPhotos;
  }

  private int activeFilter() {
    return burstMembers == null ? rankFilter : burstStarsOnly ? 1 : 0;
  }

  private void toggleStar(int position) {
    if (burstMembers == null
        || selecting
        || position >= displayed.size()
        || remounting(position)
        || !requireCurrentBurstGrouping(position)) return;
    saveStars(displayed.get(position));
  }

  private void toggleCheckedStars() {
    if (!savingStars
        && burstMembers != null
        && !selectionRemounting()
        && requireCurrentBurstGrouping(-1)) {
      List<Integer> targets = selectedBurstMembers();
      if (targets.size() == selectedPhotos.size()) saveStars(targets);
    }
  }

  private void saveStars(List<Integer> targets) {
    if (targets.isEmpty()) return;
    RankingStore owner = rankingStore;
    RankingStore.Snapshot snapshot = displayedRanks;
    try {
      Set<String> ids = rankingIds(targets);
      for (int member : targets) PhotoContentIndex.observe(photos.get(member));
      boolean choose = !stars(snapshot, burstMembers).containsAll(ids);
      boolean batch = selecting;
      if (batch) {
        savingStars = true;
        selectionSort.setEnabled(false);
      }
      owner
          .submitSelection(snapshot, ids, choose)
          .whenCompleteAsync(
              (result, error) -> {
                if (rankingAccepted(result, error))
                  PhotoContentIndex.changed(getApplicationContext());
                if (batch) savingStars = false;
                if (isDestroyed() || isFinishing() || owner != rankingStore) return;
                if (selecting) updateSelection();
                if (rankingReadConflict(result)) rankChangedFeedback();
                else if (!rankingAccepted(result, error))
                  feedback(StatusView.Symbol.FAILED, "セレクトを保存できませんでした", null, "");
                else if (grid != null)
                  grid.announceForAccessibility(choose ? "セレクトしました" : "セレクトを解除しました");
              },
              main::post);
    } catch (IOException | IllegalArgumentException e) {
      reportUnreadableRanking(snapshot, this::gallery);
    }
  }

  private void shareBurstStars() {
    if (burstMembers == null || !requireCurrentBurstGrouping(-1)) return;
    RankingStore.Snapshot snapshot = displayedRanks;
    try {
      Set<String> selected = stars(snapshot, burstMembers);
      List<PhotoRepository.Photo> chosen = new ArrayList<>();
      for (int member : burstMembers) {
        PhotoRepository.Photo photo = photos.get(member);
        if (selected.contains(photo.selectionId())) {
          if (GalleryRemount.pending(photo.uri)) {
            explainGalleryWait(-1, true);
            return;
          }
          chosen.add(photo);
        }
      }
      List<PhotoRepository.Photo> source = photos;
      List<Integer> scope = List.copyOf(burstMembers);
      if (!chosen.isEmpty())
        shareMenu(
            chosen,
            snapshot,
            () -> {
              if (source != photos || !scope.equals(burstMembers)) return false;
              try {
                return selected.equals(stars(rankingStore.snapshot(), scope));
              } catch (IOException | IllegalArgumentException unavailable) {
                return false;
              }
            });
    } catch (IOException | IllegalArgumentException e) {
      reportUnreadableRanking(snapshot, this::gallery);
    }
  }

  private void rebuildDisplayed() {
    photoBundles.clear();
    for (List<Integer> group : bundles) for (int member : group) photoBundles.put(member, group);
    displayedRanks = rankingStore.snapshot();
    rankFilterReadFailed = false;
    if (activeFilter() != 0 && displayedRanks.phase() != RankingStore.Phase.READY) {
      displayed = new ArrayList<>();
      return;
    }
    RankingStore.Snapshot snapshot = displayedRanks;
    try {
      displayed =
          RankedPhotoGroups.filter(
              photos,
              burstMembers == null ? bundles : List.of(burstMembers),
              burstMembers != null,
              activeFilter(),
              snapshot);
    } catch (IOException | IllegalArgumentException unreadable) {
      rankFilterReadFailed = true;
      displayed = new ArrayList<>();
    }
  }

  private void beginSelection() {
    if (photos.isEmpty() || !requireCurrentBurstGrouping(-1)) return;
    showShareSelectionNotice(false);
    selecting = true;
    bestOnly = burstMembers == null;
    selectedPhotos.clear();
    gallery();
  }

  private int savedBurstGapMillis() {
    return BurstGapSettings.readMillis(SettingsRepository.open(this));
  }

  private boolean requireCurrentBurstGrouping(int position) {
    if (indexedBurstGapMillis == savedBurstGapMillis()) return true;
    awaitingPhotoStatus = true;
    listStatus.begin("連写のまとめ方を更新しています");
    explainGalleryWait(position, false);
    return false;
  }

  private boolean selectionRemounting() {
    if (!GalleryRemount.state.pending()) return false;
    for (String selected : selectedPhotos) {
      if (GalleryRemount.pending(Uri.parse(selected))) {
        explainGalleryWait(-1, true);
        return true;
      }
    }
    return false;
  }

  private void toggleVisibleSelection() {
    showShareSelectionNotice(false);
    boolean remove = allVisibleSelected();
    for (List<Integer> members : displayed)
      for (int member : members) {
        if (photos.get(member).isVideo() || GalleryRemount.pending(photos.get(member).uri))
          continue;
        String key = photos.get(member).uri.toString();
        if (remove) selectedPhotos.remove(key);
        else selectedPhotos.add(key);
      }
    adapter.notifyDataSetChanged();
    updateSelection();
  }

  private void libraryMenu() {
    finishAlbumWait(AlbumAction.LEFT);
    galleryMenu();
  }

  private void selectionControls() {
    DiagnosticLog.event("screen.selectionControls", 0);
    selectionCount = new SelectionUi.Summary(this);
    root.addView(selectionCount);
    selectionRankStatus = status(StatusView.Symbol.RUNNING, "", "セレクトを読み込んでいます");
    selectionRankStatus.setTag("selection-rank-status");
    root.addView(selectionRankStatus);
    SelectionUi.BestSwitch check = new SelectionUi.BestSwitch(this);
    check.setChecked(bestOnly);
    check.setOnClickListener(GalleryUi::feedback);
    check.setOnCheckedChangeListener(
        (v, enabled) -> {
          showShareSelectionNotice(false);
          bestOnly = enabled;
          updateSelection();
        });
    if (burstMembers == null) root.addView(check, new LinearLayout.LayoutParams(-1, -2));
    selectionShareNotice = label("共有する写真が変わりました。もう一度「共有」を押して確認してください", 14, TEXT);
    selectionShareNotice.setTag("selection-share-notice");
    selectionShareNotice.setPadding(dp(16), dp(6), dp(16), dp(6));
    selectionShareNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    selectionShareNotice.setVisibility(selectionShareNeedsReview ? View.VISIBLE : View.GONE);
    root.addView(selectionShareNotice, new LinearLayout.LayoutParams(-1, -2));
    selectionShare = SelectionUi.action(this, "共有", true, this::shareSelection);
    selectionSort = SelectionUi.action(this, "セレクト", false, this::toggleCheckedStars);

    if (burstMembers == null) selectionSort.setVisibility(View.GONE);
    root.addView(LibraryUi.actionBar(this, selectionSort, selectionShare));
    updateSelection();
  }

  private void updateSelection() {
    if (!selecting || selectionCount == null) return;
    SelectionResult result = selectionResult();
    subtitle.setText(selectedPhotos.size() + "枚選択");
    subtitle.setVisibility(selectedPhotos.isEmpty() ? View.GONE : View.VISIBLE);
    Set<String> visible = new HashSet<>();
    for (List<Integer> members : displayed)
      for (int member : members) visible.add(photos.get(member).uri.toString());
    int hidden = 0;
    for (String key : selectedPhotos) if (!visible.contains(key)) hidden++;
    List<Integer> bulkTargets = burstMembers == null ? List.of() : selectedBurstMembers();
    int outside = burstMembers == null ? 0 : selectedPhotos.size() - bulkTargets.size();
    boolean rankUnavailable = result.retryRanking;
    selectionCount.setVisibility(rankUnavailable ? View.GONE : View.VISIBLE);
    selectionRankStatus.setVisibility(rankUnavailable ? View.VISIBLE : View.GONE);
    if (rankUnavailable) {
      if (result.ranks.phase() == RankingStore.Phase.PENDING) {
        selectionRankStatus.begin("セレクトを読み込んでいます");
      } else {
        selectionRankStatus.show(
            StatusView.Symbol.FAILED,
            "",
            "セレクトを読み込めませんでした",
            () -> {
              rankingStore.retryLoad();
              presentedSelection = null;
              updateSelection();
            },
            "再試行");
      }
    }
    selectionCount.counts(
        result.photos.size(),
        hidden - outside,
        result.unresolved.size(),
        outside,
        !selectedPhotos.isEmpty());

    if (selectionTitle != null)
      selectionTitle.setText(selectedPhotos.isEmpty() ? "写真を選択" : selectedPhotos.size() + "枚を選択");
    if (burstMembers != null) {
      selectionSort.setEnabled(false);
      try {
        boolean clear =
            !bulkTargets.isEmpty()
                && stars(result.ranks, burstMembers).containsAll(rankingIds(bulkTargets));
        String action = clear ? "セレクトを解除" : "セレクト";
        selectionSort.setText(action);
        selectionSort.setContentDescription(action);
        selectionSort.setEnabled(
            !savingStars
                && !bulkTargets.isEmpty()
                && outside == 0
                && result.ranks.phase() == RankingStore.Phase.READY);
      } catch (IOException | IllegalArgumentException e) {
        selectionSort.setEnabled(false);
      }
    }
    ShareCapacityChecks.Snapshot capacity =
        shareCapacity.request(rankUnavailable ? List.of() : result.photos);
    selectionCount.capacity(result.photos.isEmpty() ? null : capacity.available);
    selectionShare.setEnabled(
        !rankUnavailable
            && ((!result.photos.isEmpty() && capacity.available.actionable())
                || (result.photos.isEmpty() && !result.unresolved.isEmpty())));
    selectionShare.setContentDescription(
        "共有"
            + (!rankUnavailable && !result.photos.isEmpty()
                ? "。" + capacity.available.description()
                : ""));
    selectionShare.setStateDescription(selectionShare.isEnabled() ? null : "使えません");
    String allLabel = allVisibleSelected() ? "表示分を解除" : "表示分を選択";
    selectionAll.setText(allLabel);
    selectionAll.setContentDescription(allVisibleSelected() ? "表示中の写真の選択を解除" : "表示中の写真をすべて選択");
    selectionAll.setTooltipText(allLabel);
  }

  private List<Integer> selectedBurstMembers() {
    List<Integer> targets = new ArrayList<>();
    for (int member : burstMembers) {
      if (selectedPhotos.contains(photos.get(member).uri.toString())) targets.add(member);
    }
    return targets;
  }

  private Set<String> rankingIds(List<Integer> targets) throws IOException {
    Set<String> ids = new HashSet<>();
    for (int member : targets) ids.add(photos.get(member).selectionId());
    return ids;
  }

  private void endSelection() {
    showShareSelectionNotice(false);
    selecting = false;
    shareCapacity.clearSelection();
    selectedPhotos.clear();
    selectionCount = null;
    selectionShare = null;

    gallery();
  }

  private void shareSelection() {
    if (selectionRemounting()) return;
    DiagnosticLog.event("screen.shareSelection", 0);
    SelectionResult result = selectionResult();
    if (result.retryRanking) {
      reportUnreadableRanking(
          result.ranks,
          () -> {
            presentedSelection = null;
            updateSelection();
          });
      return;
    }
    if (result.photos.isEmpty() || !shareCapacity.snapshot(result.photos).available.actionable())
      return;
    showShareSelectionNotice(false);
    shareMenu(result.photos, result.ranks, () -> isCurrentSelection(result));
  }

  private void leaveRanking() {
    if (rankingFromSelection) {
      burstMembers = selectionBurst;
      rankingFromSelection = false;
    }
    gallery();
  }

  private void chooseFilter() {
    if (selecting) return;
    DiagnosticLog.event("screen.photoFilter", 0);
    rankFilterSheet =
        new PhotoFilterSheet(
            this,
            filter,
            rankFilter,
            this::countPhotoFilter,
            this::applyPhotoFilter,
            () -> rankingStore.retryLoad());
    rankFilterSheet.show();
  }

  private void countPhotoFilter(
      String camera, int rank, java.util.function.Consumer<PhotoFilterSheet.CountResult> result) {
    // A queued index load posts its UI snapshot before this barrier reaches the UI thread.
    scans.execute(
        () ->
            main.post(
                () -> {
                  if (isDestroyed() || isFinishing()) return;
                  RankingStore owner = rankingStore;
                  RankingStore.Snapshot ranks = owner.snapshot();
                  if (rank != 0 && ranks.phase() != RankingStore.Phase.READY) {
                    result.accept(
                        ranks.phase() == RankingStore.Phase.PENDING
                            ? PhotoFilterSheet.CountResult.pending()
                            : PhotoFilterSheet.CountResult.failed());
                    return;
                  }
                  String currentCamera = filter, folder = albumFolder;
                  List<PhotoRepository.Photo> current = photos;
                  List<List<Integer>> groups = bundles;
                  BooleanSupplier valid =
                      () ->
                          current == photos
                              && groups == bundles
                              && Objects.equals(folder, albumFolder)
                              && (rank == 0 || owner == rankingStore && ranks == owner.snapshot());
                  scans.execute(
                      () -> {
                        int count = -1;
                        try {
                          List<PhotoRepository.Photo> candidates = current;
                          List<List<Integer>> candidateGroups = groups;
                          if (!camera.equals(currentCamera) || current.isEmpty())
                            try (GalleryIndex catalog = new GalleryIndex(this)) {
                              GalleryIndex.Snapshot loaded = catalog.load(folder, camera);
                              candidates = loaded.photos;
                              candidateGroups = loaded.bundles;
                            }

                          count = 0;
                          for (List<Integer> group :
                              RankedPhotoGroups.filter(
                                  candidates, candidateGroups, false, rank, ranks))
                            count += group.size();
                        } catch (Exception unavailable) {
                          count = -1;
                        }
                        int value = count;
                        main.post(
                            () -> {
                              if (isDestroyed() || isFinishing()) return;
                              if (!valid.getAsBoolean()) {
                                countPhotoFilter(camera, rank, result);
                                return;
                              }
                              result.accept(
                                  value < 0
                                      ? PhotoFilterSheet.CountResult.failed()
                                      : PhotoFilterSheet.CountResult.ready(value, valid));
                            });
                      });
                }));
  }

  private void applyPhotoFilter(String camera, int rank) {
    if (selecting || rank != 0 && rankingStore.snapshot().phase() != RankingStore.Phase.READY)
      return;
    rememberGallery();
    boolean reload = !filter.equals(camera) || photos.isEmpty();
    filter = camera;
    rankFilter = rank;
    rankCache.clear();
    burstMembers = null;
    if (reload) {
      photos = new ArrayList<>();
      bundles = new ArrayList<>();
    }
    gallery();
    if (reload) loadIndexedPhotos();
  }

  private android.app.Dialog galleryMenu() {
    DiagnosticLog.event("screen.galleryMenu", 0);
    return MoreMenuUi.show(
        this,
        "設定とその他の操作",
        new String[] {
          "IDrive e2",
          "共有先の設定",
          "連写のまとめ方",
          "写真へのアクセス",
          "再読み込み",
          "写真のプレビュー",
          "処理の状況",
          "Nano Banana",
          "カメラから取り込む",
          "写真・動画の保存先"
        },
        (d, which) -> {
          switch (which) {
            case 9:
              startActivity(new Intent(this, PhotoStorageActivity.class));
              break;
            case 8:
              startActivity(CameraImportActivity.manualImportIntent(this, false));
              break;
            case 7:
              startActivity(new Intent(this, NanoBananaSettingsActivity.class));
              break;
            case 6:
              startActivity(new Intent(this, DashboardActivity.class));
              break;
            case 5:
              new GalleryUi.Sheet(this)
                  .setTitle("写真のプレビュー")
                  .setView(preparationStatus())
                  .setPositiveButton(
                      "もう一度準備する",
                      (dialog, w) -> {
                        PreviewPreparationJob.schedule(this);
                        feedback(StatusView.Symbol.PAUSED, "Loupeを閉じると準備を再開します", null, "");
                      })
                  .setNegativeButton("閉じる", null)
                  .show();
              break;
            case 0:
              startActivity(new Intent(this, E2SyncActivity.class));
              break;
            case 1:
              editTargets();
              break;
            case 2:
              var settings = SettingsRepository.open(this);
              BurstGapDialog.show(
                  this,
                  BurstGapSettings.readMillis(settings),
                  millis -> {
                    boolean changed = millis != BurstGapSettings.readMillis(settings);
                    if (!BurstGapSettings.saveMillis(settings, millis)) return false;
                    if (changed && pendingRestore != null) pendingRestore.remove("burst");
                    if (burstMembers != null) {
                      burstMembers = null;
                      gallery();
                    }
                    refreshIndex(true);
                    return true;
                  });
              break;
            case 3:
              new GalleryUi.Sheet(this)
                  .setTitle("写真へのアクセス")
                  .setItems(
                      new String[] {"写真へのアクセスを許可・変更", "RAWフォルダを追加"},
                      (dialog, choice) -> {
                        if (choice == 0) requestPhotoAccess();
                        else chooseFolder();
                      })
                  .setNegativeButton("閉じる", null)
                  .show();
              break;
            case 4:
              refreshIndex(true);
              break;
          }
        });
  }

  private String countText() {
    return burstMembers == null
        ? photos.size() + "枚 · " + bundles.size() + "組"
        : burstMembers.size() + "枚";
  }

  private void updateCount() {
    if (burstMembers != null && shareStars != null) {
      if (burstTitle != null)
        burstTitle.setText(getString(R.string.burst_frame_count, burstMembers.size()));
      shareStars.setEnabled(false);
      try {
        int count = stars(displayedRanks, burstMembers).size();
        subtitle.setText("★ " + count + "枚をセレクト");
        shareStars.setEnabled(count > 0);
      } catch (IOException | IllegalArgumentException e) {
        subtitle.setText(
            displayedRanks.phase() == RankingStore.Phase.PENDING
                ? "セレクトを読み込んでいます"
                : "セレクトを読み込めませんでした");
      }
    } else subtitle.setText(countText());
  }

  private int adjacentPhotoPosition(int direction) {
    if (burstMembers != null) {
      if (burstStarsOnly) {
        for (int i = 0; i < displayed.size(); i++)
          if (displayed.get(i).get(0) == index) {
            int next = i + direction;
            return next >= 0 && next < displayed.size() ? displayed.get(next).get(0) : -1;
          }
        return -1;
      }
      int next = burstMembers.indexOf(index) + direction;
      return next >= 0 && next < burstMembers.size() ? burstMembers.get(next) : -1;
    }
    for (int next = index + direction; next >= 0 && next < photos.size(); next += direction)
      if (!photos.get(next).isVideo()) return next;
    return -1;
  }

  private void adjacentPhoto(int direction) {
    int next = adjacentPhotoPosition(direction);
    if (next >= 0) showPhoto(next);
  }

  private void albumHome() {
    DiagnosticLog.event("screen.albumHome", 0);
    rememberGallery();
    if (viewing != null) viewing.cancel(true);
    rememberAlbums();
    albumHome = true;
    albumRequest = 0;
    libraryAlbums = true;
    detail = false;
    rankingScreen = false;
    burstMembers = null;
    advanceImageGeneration();
    base();
    shownAlbums = null;
    albumAdapter = null;
    subtitle = new TextView(this);
    listStatus = new StatusView(this);
    listStatus.begin("アルバムを読み込んでいます");
    root.addView(
        LibraryUi.toolbar(
            this,
            "アルバム",
            LibraryUi.icon(this, R.drawable.ic_settings, "設定とその他", this::libraryMenu)));
    root.addView(LibraryUi.metadata(this, subtitle, listStatus));
    root.addView(new StagedTransferStatusView(this, true));
    collectListHeader();
    body = vertical();
    root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
    addLibraryTabs(true, true);
    loadAlbums();
  }

  private void collectListHeader() {
    listHeader = vertical();
    for (int i = 0; i < root.getChildCount(); ) {
      View child = root.getChildAt(i);
      if ("burst-filter".equals(child.getTag())
          || "library-toolbar".equals(child.getTag())
          || "photo-filter-condition".equals(child.getTag())) {
        i++;
        continue;
      }
      root.removeViewAt(i);
      listHeader.addView(child);
    }
  }

  private void loadAlbums() {
    OperationBreadcrumbs.record(Phase.GALLERY_INDEX, Result.STARTED);
    DiagnosticLog.event("screen.loadAlbums", burstRequest);
    int token = generation;
    long updateVersion = indexUpdates.version();
    PendingAlbum selected = pendingAlbum;
    Map<String, VisibleThumbnail> visibleCovers = visibleThumbnails(albumGridView);
    scans.execute(
        () -> {
          if (token != generation) return;
          try (GalleryIndex catalog = new GalleryIndex(this)) {
            long mountGeneration = GalleryRemount.state.stableGeneration();
            long albumSnapshotTime = System.currentTimeMillis();
            long snapshotUptime = SystemClock.uptimeMillis();
            List<GalleryIndex.Album> albums =
                EarlyGallery.albums(
                    this, catalog.getReadableDatabase(), catalog.albums(albumSnapshotTime));
            var mounts =
                selected != null || albums.stream().anyMatch(album -> album.cover == null)
                    ? GalleryRemount.inventory(this)
                    : null;
            boolean selectedMember =
                selected != null
                    && stableAlbums(mountGeneration)
                    && albums.stream()
                        .anyMatch(
                            album -> album.cover != null && selected.folder.equals(album.folder))
                    && mounts.mounted().contains(selected.volume)
                    && GalleryIndex.containsAlbumOn(
                        catalog.getReadableDatabase(),
                        selected.folder,
                        selected.volume,
                        GalleryRemount.Access.read(this),
                        getContentResolver());
            List<PhotoRepository.Photo> covers = new ArrayList<>(albums.size());
            if (!selectedMember && !visibleCovers.isEmpty())
              for (var album : albums) if (album.cover != null) covers.add(album.cover);
            long retryDelay = catalog.removableRetryDelayMs(albumSnapshotTime);
            Map<String, Bitmap> relocations =
                selectedMember ? Map.of() : verifiedRelocatedThumbnails(visibleCovers, covers, 600);
            main.post(
                () -> {
                  if (isDestroyed()
                      || !albumHome
                      || token != generation
                      || updateVersion != indexUpdates.version()) return;
                  indexUpdates.applied(updateVersion);
                  main.removeCallbacks(retryRemovableAlbums);
                  if (albumRefreshActive() && retryDelay >= 0)
                    main.postAtTime(retryRemovableAlbums, snapshotUptime + retryDelay);
                  OperationBreadcrumbs.record(Phase.GALLERY_INDEX, Result.SUCCEEDED);
                  if (pendingAlbum != null && pendingAlbum != selected) {
                    loadAlbums();
                    return;
                  }
                  if (resumeAlbum(albums, selectedMember, mountGeneration)) return;
                  displayedMountGeneration = mountGeneration;
                  applyAlbums(albums, relocations, mounts);
                });
          } catch (Exception e) {
            main.post(
                () -> {
                  if (!isDestroyed()
                      && albumHome
                      && token == generation
                      && updateVersion == indexUpdates.version()) {
                    OperationBreadcrumbs.failure(Phase.GALLERY_INDEX, Result.FAILED);
                    finishAlbumWait(AlbumAction.FAILED);
                    listStatus.show(
                        StatusView.Symbol.FAILED, "", "アルバムを読み込めません", this::refresh, "再試行");
                  }
                });
          }
        });
  }

  private RemountState.Inventory albumMounts;

  private static String pendingStatus(RemountState.Inventory mounts, String volume) {
    if (mounts == null || !mounts.known()) return "SDカードの接続を確認中";
    return mounts.mounted().contains(volume) ? "写真を確認中" : "接続後に開きます";
  }

  private String unavailableAlbumStatus(String volume) {
    if (albumMounts == null || volume == null || !albumMounts.known()) return "SDカードの接続を確認中";
    return albumMounts.mounted().contains(volume) ? "写真を確認中" : "SDカードの接続待ち";
  }

  private void applyAlbums(
      List<GalleryIndex.Album> albums,
      Map<String, Bitmap> relocations,
      RemountState.Inventory mounts) {
    boolean changed = !sameAlbums(shownAlbums, albums) || !Objects.equals(albumMounts, mounts);
    if (retryCoversAfterMount && !GalleryRemount.state.pending()) {
      retryCoversAfterMount = false;
      changed = true;
    }
    albumMounts = mounts;
    if (albums.isEmpty()) {
      if (!android.text.TextUtils.equals("写真がありません", listStatus.getContentDescription()))
        listStatus.show(StatusView.Symbol.EMPTY, "写真がありません");
    } else if (listStatus.getVisibility() == View.VISIBLE || shownAlbums == null) {
      listStatus.finish();
    }
    if (!changed) return;

    rememberAlbums();
    relocatedThumbnails = relocations;
    shownAlbums = albums;
    subtitle.setText(albums.size() + "件");
    if (albumAdapter == null) {
      albumGridView = new ScrollingGrid(this);
      observeScrollStops(albumGridView, 2);
      albumGridView.addHeaderView(listHeader, null, false);
      AlbumListUi.configureGrid(this, albumGridView);
      albumAdapter =
          new BaseAdapter() {
            public int getCount() {
              return shownAlbums.size();
            }

            public Object getItem(int p) {
              return shownAlbums.get(p);
            }

            public long getItemId(int p) {
              return p;
            }

            public View getView(int p, View reused, ViewGroup parent) {
              LinearLayout cell =
                  reused instanceof LinearLayout existing
                      ? existing
                      : AlbumListUi.cell(MainActivity.this);
              GalleryIndex.Album album = shownAlbums.get(p);
              ImageView cover = (ImageView) cell.getChildAt(0);
              TextView caption = (TextView) cell.getChildAt(1);
              caption.setText(album.name());
              boolean available = album.cover != null;
              boolean waiting = pendingAlbum != null && pendingAlbum.matches(album);
              cell.setEnabled(true);
              cell.setAccessibilityLiveRegion(
                  waiting
                      ? View.ACCESSIBILITY_LIVE_REGION_POLITE
                      : View.ACCESSIBILITY_LIVE_REGION_NONE);
              String status =
                  waiting
                      ? pendingAlbumStatus
                      : available ? album.count + "枚" : unavailableAlbumStatus(album.volume);
              ((TextView) cell.getChildAt(2)).setText(status);
              cell.setContentDescription("アルバム、" + album.folder + "、" + status);
              if (available) {
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                scrollingThumbnailInto(cover, album.cover, 600, success -> {});
              } else {
                if (cover.getTag() instanceof ImageLoad previous) cancelImageLoad(previous);
                cover.setTag(null);
                cover.setStateDescription(null);
                cover.setScaleType(ImageView.ScaleType.CENTER);
                cover.setImageResource(R.drawable.ic_nav_albums);
              }
              return cell;
            }
          };
      albumGridView.setCells(albumAdapter);
      albumGridView.onCellClick(
          (p, v, pos, id) -> {
            if (pos >= 0 && pos < shownAlbums.size()) selectAlbum(shownAlbums.get(pos));
          });
      body.addView(albumGridView, new LinearLayout.LayoutParams(-1, -1));
    } else {
      albumAdapter.notifyDataSetChanged();
    }
    positions.restoreAlbums(albumGridView);
    if (!albums.isEmpty() && !reportedAlbums) {
      reportedAlbums = true;
      albumGridView.postOnAnimation(this::reportFullyDrawn);
    }
  }

  private record PendingAlbum(String folder, String volume, long request, long started) {
    boolean matches(GalleryIndex.Album album) {
      return volume.equals(album.volume) && folder.equals(album.folder);
    }
  }

  private long displayedMountGeneration = -1;
  private String pendingAlbumStatus;
  private final Runnable checkAlbumMount = this::checkAlbumMount;

  // Volume callbacks can be missed. Probe just the inventory, even while the index worker is busy.
  private void checkAlbumMount() {
    PendingAlbum selected = pendingAlbum;
    if (selected == null || !albumRefreshActive()) return;
    scans.execute(
        () -> {
          var mounts = GalleryRemount.inventory(this);
          boolean mounted = mounts.mounted().contains(selected.volume);
          main.post(
              () -> {
                if (pendingAlbum != selected || !albumRefreshActive()) return;
                long elapsed = SystemClock.elapsedRealtime() - selected.started;
                String status = pendingStatus(mounts, selected.volume);
                if (mounted && elapsed >= 5_000) status += "（" + elapsed / 1000 + "秒）";
                if (!status.equals(pendingAlbumStatus) || !mounts.equals(albumMounts)) {
                  albumMounts = mounts;
                  pendingAlbumStatus = status;
                  albumAdapter.notifyDataSetChanged();
                }
                if (mounted) {
                  if (!GalleryRemount.state.pending() && !stableAlbums(displayedMountGeneration))
                    loadAlbums();
                  else if (!refreshRequests.running()) refreshIndex(false);
                }
                main.postDelayed(
                    checkAlbumMount, mounted ? RemovableGalleryAlbums.MOUNTED_RETRY_MILLIS : 1_000);
              });
        });
  }

  private final Runnable albumTimeout =
      () -> {
        if (pendingAlbum == null) return;
        finishAlbumWait(AlbumAction.TIMEOUT);
        feedback(StatusView.Symbol.FAILED, "SDカードの接続を確認して、もう一度タップしてください", null, "");
      };

  private static boolean stableAlbums(long mountGeneration) {
    return mountGeneration >= 0 && mountGeneration == GalleryRemount.state.stableGeneration();
  }

  private void selectAlbum(GalleryIndex.Album album) {
    if (!albumRefreshActive()) return;
    if (pendingAlbum != null && pendingAlbum.matches(album)) return;
    finishAlbumWait(AlbumAction.REPLACED);
    long request = DiagnosticLog.id();
    DiagnosticLog.event("screen.album_tap", request);
    if (album.cover != null
        && !GalleryRemount.pending(album.cover.uri)
        && (album.volume == null || stableAlbums(displayedMountGeneration))) {
      openAlbum(album.folder, request);
      return;
    }
    if (album.volume == null) {
      StorageDiagnostics.album(this, request, AlbumAction.UNKNOWN_VOLUME, 0);
      feedback(StatusView.Symbol.PAUSED, "SDカードの接続を確認してください", null, "");
    } else {
      pendingAlbum =
          new PendingAlbum(album.folder, album.volume, request, SystemClock.elapsedRealtime());
      StorageDiagnostics.album(
          this, request, album.cover == null ? AlbumAction.WAIT_MOUNT : AlbumAction.WAIT_INDEX, 0);
      pendingAlbumStatus = pendingStatus(albumMounts, album.volume);
      albumAdapter.notifyDataSetChanged();
      main.postDelayed(albumTimeout, 90_000);
      checkAlbumMount();
    }
    if (GalleryRemount.state.pending() && !refreshRequests.running()) refreshIndex(false);
  }

  private boolean resumeAlbum(
      List<GalleryIndex.Album> albums, boolean selectedMember, long mountGeneration) {
    if (pendingAlbum == null || !albumRefreshActive() || !stableAlbums(mountGeneration))
      return false;
    for (var album : albums) {
      if (!pendingAlbum.folder.equals(album.folder)) continue;
      if (album.cover == null && pendingAlbum.matches(album)) return false;
      if (!selectedMember) break;
      long request = pendingAlbum.request;
      finishAlbumWait(AlbumAction.OPEN);
      openAlbum(album.folder, request);
      return true;
    }
    // A newer inventory can still restore a missing folder. A positive match above is
    // already backed by a committed inventory for this mount generation.
    if (refreshRequests.running()) return true;
    finishAlbumWait(AlbumAction.CHANGED);
    feedback(StatusView.Symbol.PAUSED, "アルバムを確認できません。もう一度選んでください", null, "");
    return false;
  }

  private void finishAlbumWait(AlbumAction action) {
    if (pendingAlbum == null) return;
    main.removeCallbacks(albumTimeout);
    main.removeCallbacks(checkAlbumMount);
    StorageDiagnostics.album(
        this, pendingAlbum.request, action, SystemClock.elapsedRealtime() - pendingAlbum.started);
    pendingAlbum = null;
    if (albumAdapter != null) albumAdapter.notifyDataSetChanged();
  }

  private void openAlbum(String folder, long request) {
    albumRequest = request;
    rememberAlbums();
    albumFolder = folder;
    filter = "すべて";
    rankCache.clear();
    photos = new ArrayList<>();
    bundles = new ArrayList<>();
    gallery();
    loadIndexedPhotos();
  }

  private static boolean sameAlbums(
      List<GalleryIndex.Album> current, List<GalleryIndex.Album> next) {
    if (current == null || current.size() != next.size()) return false;
    for (int i = 0; i < current.size(); i++) {
      GalleryIndex.Album left = current.get(i), right = next.get(i);
      if (!left.folder.equals(right.folder)
          || !Objects.equals(left.volume, right.volume)
          || left.count != right.count
          || !samePhoto(left.cover, right.cover)) return false;
    }
    return true;
  }

  private static boolean samePhotos(
      List<PhotoRepository.Photo> current, List<PhotoRepository.Photo> next) {
    if (current.size() != next.size()) return false;
    for (int i = 0; i < current.size(); i++)
      if (!samePhoto(current.get(i), next.get(i))) return false;
    return true;
  }

  /** The displayed location, file revision and preserved identity can change independently. */
  private static boolean samePhoto(PhotoRepository.Photo left, PhotoRepository.Photo right) {
    if (left == null || right == null) return left == right;
    return Objects.equals(left.uri, right.uri)
        && Objects.equals(left.name, right.name)
        && Objects.equals(left.folder, right.folder)
        && left.size == right.size
        && left.modified == right.modified
        && left.taken == right.taken
        && left.added == right.added
        && left.created == right.created
        && Objects.equals(left.records, right.records)
        && Objects.equals(left.movedIdentity, right.movedIdentity)
        && Objects.equals(left.mediaRevision, right.mediaRevision)
        && Objects.equals(left.shareSourceRevision, right.shareSourceRevision);
  }

  private static boolean sameFrames(
      List<PhotoRepository.Photo> before,
      List<Integer> open,
      GalleryIndex.Snapshot next,
      LiveBurst live) {
    if (live == null || open.size() != live.members().size()) return false;
    for (int i = 0; i < open.size(); i++)
      if (!samePhoto(before.get(open.get(i)), next.photos.get(live.members().get(i)))) return false;
    return true;
  }

  private void loadIndexedPhotos() {
    if (photos.isEmpty() && subtitle.length() == 0 && !awaitingPhotoStatus) {
      awaitingPhotoStatus = true;
      listStatus.begin("写真の一覧を読み込んでいます");
    }
    OperationBreadcrumbs.record(Phase.GALLERY_INDEX, Result.STARTED);
    DiagnosticLog.event("screen.loadIndexedPhotos", burstRequest);
    int token = generation;
    long updateVersion = indexUpdates.version();
    Map<String, VisibleThumbnail> visiblePhotos = visibleThumbnails(grid);
    List<PhotoRepository.Photo> shownPhotos = photos;
    List<Integer> openBurst = burstMembers;
    String folder = albumFolder, selected = filter;
    Set<String> selectionAtLoad = Set.copyOf(selectedPhotos);
    Bundle restoreAtLoad = pendingRestore;
    scans.execute(
        () -> {
          if (token != generation) return;
          try (GalleryIndex catalog = new GalleryIndex(this)) {
            var sdObservations = SdImportLatency.indexObservations();
            GalleryIndex.Snapshot snapshot =
                EarlyGallery.load(this, catalog, folder, selected, sdObservations);
            LiveBurst live =
                openBurst == null ? null : LiveBurst.match(shownPhotos, openBurst, snapshot);
            boolean unchangedBurst = sameFrames(shownPhotos, openBurst, snapshot, live);
            boolean photosChanged = !samePhotos(shownPhotos, snapshot.photos);
            Set<String> restoredSelection =
                restoreAtLoad == null
                    ? null
                    : restoreSelection(
                        restoreAtLoad.getStringArrayList("selectionKeys"),
                        restoreAtLoad.getStringArrayList("selection"),
                        snapshot.photos);
            Set<String> remappedSelection =
                photosChanged
                    ? restoreSelection(
                        selectionKeys(selectionAtLoad, shownPhotos), null, snapshot.photos)
                    : selectionAtLoad;
            Map<String, Bitmap> relocations =
                verifiedRelocatedThumbnails(visiblePhotos, snapshot.photos, 400);
            main.post(
                () -> {
                  var decision =
                      PhotoListUpdate.decide(
                          !isDestroyed() && token == generation && libraryScreen().showsPhotoList(),
                          openBurst,
                          burstMembers,
                          live != null && !unchangedBurst,
                          () -> snapshot.burstGapMillis == savedBurstGapMillis());
                  switch (decision) {
                    case DISCARD -> {
                      return;
                    }
                    case RETRY_PENDING -> {
                      applyPendingIndexUpdate();
                      return;
                    }
                    case KEEP_FOR_PARENT -> {
                      indexUpdates.retain();
                      return;
                    }
                    case APPLY -> {
                      if (openBurst != null
                          && grid.deferBurstUpdate(
                              () -> {
                                if (token == generation && !isDestroyed())
                                  applyPendingIndexUpdate();
                              })) return;
                    }
                  }

                  // Another read from this view can finish while this one is queued.
                  boolean replacePhotos =
                      shownPhotos == photos ? photosChanged : !samePhotos(photos, snapshot.photos);
                  boolean changed = replacePhotos || !bundles.equals(snapshot.bundles);
                  indexUpdates.applied(updateVersion);
                  indexedBurstGapMillis = snapshot.burstGapMillis;
                  if (sdObservations != null)
                    sdObservations.applied(
                        snapshot.photos.size(), folder != null, !"すべて".equals(selected));
                  OperationBreadcrumbs.record(Phase.GALLERY_INDEX, Result.SUCCEEDED);
                  DiagnosticLog.event(
                      "screen.index_applied",
                      0,
                      "count",
                      snapshot.photos.size(),
                      "groups",
                      snapshot.bundles.size());

                  if (galleryWait != null
                      && !GalleryRemount.state.pending()
                      && indexedBurstGapMillis == savedBurstGapMillis()) clearGalleryWait();
                  var priorPhotos = photos;
                  var priorDisplay = displayed;
                  var priorRanks = displayedRanks;
                  GalleryPosition position = null;
                  if (changed) {
                    relocatedThumbnails = relocations;
                    position = GalleryPosition.capture(grid, photos, displayed);
                    if (live != null) {
                      if (position != null) position = position.relocated(live);
                      burstMembers = live.members();
                      positions.bind(albumFolder, filter, rankFilter, burstMembers);
                      DiagnosticLog.event(
                          "burst.updated", burstRequest, "count", burstMembers.size());
                    }
                    if (replacePhotos) {
                      Set<String> liveSelection =
                          shownPhotos == photos && selectionAtLoad.equals(selectedPhotos)
                              ? remappedSelection
                              : restoreSelection(
                                  selectionKeys(selectedPhotos, photos), null, snapshot.photos);
                      photos = snapshot.photos;
                      selectedPhotos.clear();
                      selectedPhotos.addAll(liveSelection);
                    }
                    bundles = snapshot.bundles;
                    importLegacyStars();
                    rankCache.clear();
                    presentedSelection = null;
                  }
                  if (pendingRestore != null && indexedBurstGapMillis == savedBurstGapMillis()) {
                    Bundle restored = pendingRestore;
                    pendingRestore = null;
                    selecting = restored.getBoolean("selecting");
                    bestOnly = restored.getBoolean("bestOnly", true);
                    selectedPhotos.clear();
                    selectedPhotos.addAll(restoredSelection);
                    burstMembers = restoredBurst(restored);
                    if (burstMembers != null) bestOnly = false;
                    gallery();
                    return;
                  }
                  boolean retryPreviews = retryGridAfterMount && !GalleryRemount.state.pending();
                  if (retryPreviews) retryGridAfterMount = false;
                  if (changed) {
                    rebuildDisplayed();
                    updateRankEmpty(displayedRanks);
                    // A transfer can replace one URI without changing the rows. Avoid
                    // recycling the rest of the viewport or interrupting an active tap.
                    if (live != null
                        || selecting
                        || position == null
                        || priorRanks != displayedRanks
                        || !priorDisplay.equals(displayed)
                        || retryPreviews
                        || !refreshPhotoCells(priorPhotos)) {
                      adapter.notifyDataSetChanged();
                      if (position == null) positions.restore(grid, photos, displayed);
                      else position.restore(grid, photos, displayed);
                    }
                    if (selecting) updateSelection();
                  } else if (retryPreviews) {
                    adapter.notifyDataSetChanged();
                  }
                  if (!selecting && !countText().contentEquals(subtitle.getText())) updateCount();
                  if (awaitingPhotoStatus) {
                    awaitingPhotoStatus = false;
                    listStatus.finish();
                  }
                });
          } catch (Exception e) {
            main.post(
                () -> {
                  if (!isDestroyed()
                      && token == generation
                      && updateVersion == indexUpdates.version()
                      && libraryScreen().showsPhotoList()) {
                    awaitingPhotoStatus = true;
                    OperationBreadcrumbs.failure(Phase.GALLERY_INDEX, Result.FAILED);
                    listStatus.show(
                        StatusView.Symbol.FAILED, "", "一覧を読み込めませんでした", this::refresh, "再試行");
                  }
                });
          }
        });
  }

  /** A restored burst must still contain precisely the same photos after reindexing. */
  private List<Integer> restoredBurst(Bundle saved) {
    ArrayList<String> keys = saved.getStringArrayList("burstKeys");
    if (keys == null) return restoredBurst(saved.getStringArrayList("burst"));
    return restoreBurstKeys(keys, photos, bundles);
  }

  static List<Integer> restoreBurstKeys(
      List<String> keys, List<PhotoRepository.Photo> available, List<List<Integer>> groups) {
    if (keys.size() < 2 || new HashSet<>(keys).size() != keys.size()) return null;
    Set<String> expected = new HashSet<>(keys);
    var moved = relocationKeys(keys);
    for (List<Integer> members : groups) {
      if (members.size() != keys.size()) continue;
      Set<String> current = new HashSet<>();
      for (int member : members) current.add(restoredKey(available.get(member), moved));
      if (current.equals(expected)) return new ArrayList<>(members);
    }
    return null;
  }

  static ArrayList<String> selectionKeys(
      Collection<String> chosen, List<PhotoRepository.Photo> available) {
    Set<String> selected = new HashSet<>(chosen);
    ArrayList<String> keys = new ArrayList<>();
    if (selected.isEmpty()) return keys;
    for (PhotoRepository.Photo photo : available)
      if (selected.contains(photo.uri.toString())) keys.add(selectionKey(photo));
    return keys;
  }

  static Set<String> restoreSelection(
      List<String> keys, Collection<String> legacy, List<PhotoRepository.Photo> available) {
    Set<String> result = new LinkedHashSet<>();
    if (keys == null) {
      if (legacy == null) return result;
      Set<String> old = new HashSet<>(legacy);
      for (PhotoRepository.Photo photo : available)
        if (photo.shareSourceRevision == null && old.contains(photo.uri.toString()))
          result.add(photo.uri.toString());
      return result;
    }
    if (keys.isEmpty()) return result;
    Set<String> wanted = new HashSet<>(keys);
    var moved = relocationKeys(keys);
    Map<String, String> matches = new LinkedHashMap<>();
    Set<String> ambiguous = new HashSet<>();
    for (PhotoRepository.Photo photo : available) {
      String key = restoredKey(photo, moved);
      if (!wanted.contains(key)) continue;
      if (matches.putIfAbsent(key, photo.uri.toString()) != null) ambiguous.add(key);
    }
    for (var match : matches.entrySet())
      if (!ambiguous.contains(match.getKey())) result.add(match.getValue());
    return result;
  }

  // Only a recorded move can carry a previous selection across provider rows.
  static Map<String, String> relocationKeys(List<String> keys) {
    Map<String, String> moved = new HashMap<>();
    for (String key : keys) {
      int separator = key.indexOf(':');
      String identity = separator < 0 ? key : key.substring(0, separator);
      moved.merge(identity, key, (a, b) -> "");
    }
    return moved;
  }

  static String restoredKey(PhotoRepository.Photo photo, Map<String, String> moved) {
    String key = selectionKey(photo);
    int separator = key.indexOf(':');
    if (photo.movedIdentity == null || separator < 0) return key;
    String identity = key.substring(0, separator);
    String previous = moved.get(identity);
    if (previous == null) return key;
    // A failed epoch lookup is not a storage transition. Require observations
    // on both sides in addition to the preserved logical identity.
    boolean toSd = key.endsWith(":sd") && previous.startsWith(identity + ":primary:");
    boolean toPhone = key.startsWith(identity + ":primary:") && previous.endsWith(":sd");
    return toSd || toPhone ? previous : key;
  }

  static String selectionKey(PhotoRepository.Photo photo) {
    try {
      String identity = PhotoKeyDigest.sha256(photo.tagSource());
      var revision = photo.shareSourceRevision;
      if (photo.mediaRevision != null) {
        var pin = photo.mediaRevision;
        if (!PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(pin.canonical())))
          return identity + ":sd";
        revision = new ShareSourceRevision(pin.epoch(), pin.added(), pin.modified());
      }
      if (revision == null) return identity;
      boolean primary =
          photo.mediaRevision != null
              || PhotoStorage.PRIMARY.equals(PhotoStorage.volumeOf(photo.uri));
      return identity
          + (primary ? ":primary:" : ":volume:")
          + PhotoKeyDigest.sha256(revision.toString());
    } catch (IOException unavailable) {
      throw new IllegalStateException("Could not identify selected photo", unavailable);
    }
  }

  private List<Integer> restoredBurst(List<String> scope) {
    if (scope == null || scope.size() < 2) return null;
    Set<String> expected = new HashSet<>(scope);
    for (List<Integer> members : bundles) {
      if (members.size() != scope.size()) continue;
      Set<String> current = new HashSet<>();
      for (int member : members) current.add(photos.get(member).uri.toString());
      if (current.equals(expected)) return new ArrayList<>(members);
    }
    return null;
  }

  private void refresh() {
    DiagnosticLog.event("screen.refresh", 0);
    refreshIndex(false);
  }

  private void refreshIndex(boolean force) {
    if (!refreshRequests.start(force)) return;
    Context app = getApplicationContext();
    GalleryIndex.WORKER.execute(
        () -> {
          Exception failure = null;
          try {
            GalleryIndex.rebuild(app, force, () -> false);
          } catch (Exception e) {
            failure = e;
          }
          final boolean failed = failure != null;
          main.post(
              () -> {
                int next = refreshRequests.finish();
                if (isDestroyed()) return;
                if (failed) {
                  finishAlbumWait(AlbumAction.FAILED);
                  feedback(
                      StatusView.Symbol.FAILED,
                      "写真の一覧を更新できませんでした。保存済みの一覧を表示しています。",
                      this::refresh,
                      "再読み込み");
                }
                if (!failed) {
                  // A preceding background job may have published the current index.
                  indexUpdates.published();
                  applyPendingIndexUpdate();
                }
                if (next != IndexRefreshRequests.NONE)
                  refreshIndex(next == IndexRefreshRequests.FORCE);
              });
        });
  }

  private void applyPendingIndexUpdate() {
    LibraryScreen shown = libraryScreen();
    if (!indexUpdates.canApply(shown)) return;
    if (shown == LibraryScreen.ALBUMS) loadAlbums();
    else loadIndexedPhotos();
  }

  private void requestPhotoAccess() {
    if (Build.VERSION.SDK_INT >= 34)
      requestPermissions(
          new String[] {
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
          },
          1);
    else if (Build.VERSION.SDK_INT >= 33)
      requestPermissions(
          new String[] {
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO
          },
          1);
    else requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
  }

  private long earlyVersion;
  private boolean earlyReadQueued;

  private final Runnable earlyChanged = this::readEarlyPhotos;

  private void readEarlyPhotos() {
    if (!albumForeground
        || repository == null
        || earlyReadQueued
        || earlyVersion == EarlyDisplay.version()) return;
    earlyVersion = EarlyDisplay.version();
    rankCache.clear();
    indexUpdates.published();
    LibraryScreen screen = libraryScreen();
    if (!indexUpdates.canApply(screen)) {
      // A read begun before opening the viewer must not clear this deferred update.
      return;
    }
    // Reads share a serial executor. Do not invalidate an in-flight album read on
    // every receipt, or a continuous import could starve the first presentation.
    earlyReadQueued = true;
    applyPendingIndexUpdate();
    scans.execute(
        () ->
            main.post(
                () -> {
                  earlyReadQueued = false;
                  if (!isDestroyed()) readEarlyPhotos();
                }));
  }

  protected void onResume() {
    super.onResume();
    albumForeground = true;
    EarlyDisplay.listen(earlyChanged);
    try {
      getSystemService(StorageManager.class)
          .registerStorageVolumeCallback(getMainExecutor(), albumVolumes);
      watchingVolumes = true;
    } catch (RuntimeException unavailable) {
      // MediaStore changes and foreground refresh still cover devices without volume callbacks.
    }
    StagedPhotoTransfer.kick(this);
    rankingForeground = true;
    watchRankings();
    quickImportOpening = false;
    var filter = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
    filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
    if (Build.VERSION.SDK_INT >= 33)
      registerReceiver(usbChanges, filter, Context.RECEIVER_EXPORTED);
    else registerReceiver(usbChanges, filter);
    usbReceiverRegistered = true;
    StorageDiagnostics.foreground(this);
    jp.nano.rawgallery.camera.ImportProgress.INSTANCE.addListener(cameraImportChanged);
    refreshCameraImportBand.run();
    historyForeground = true;
    getSharedPreferences(ShareHistoryReceiver.PREFS, 0)
        .registerOnSharedPreferenceChangeListener(historyChanges);
    loadShareHistory();
    showShareHistoryFailure();
    if (repository != null) {
      if (resumed) {
        if (libraryScreen() == LibraryScreen.ALBUMS) {
          earlyVersion = EarlyDisplay.version();
          loadAlbums();
        } else readEarlyPhotos();
        presentedSelection = null;
        refresh();
      } else {
        resumed = true;
        refreshIndex(false);
      }
    }
  }

  private void chooseFolder() {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    i.addFlags(
        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    startActivityForResult(i, 2);
  }

  public void onRequestPermissionsResult(int code, String[] p, int[] results) {
    super.onRequestPermissionsResult(code, p, results);
    refresh();
  }

  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == 2 && result == RESULT_OK && data != null && data.getData() != null) {
      try {
        getContentResolver()
            .takePersistableUriPermission(data.getData(), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        refresh();
      } catch (SecurityException e) {
        feedback(StatusView.Symbol.PERMISSION, "読み取り許可を保存できませんでした", this::chooseFolder, "写真へのアクセス");
      }
    }
  }

  private StatusView listStatus;

  private StatusView status(StatusView.Symbol kind, String numbers, String message) {
    StatusView view = new StatusView(this);
    view.show(kind, numbers, message, null, "");
    return view;
  }

  private View preparationStatus() {
    JobState state = PreviewPreparationJob.snapshot(this);
    return status(
        StatusView.symbol(state.kind),
        state.countsKnown ? state.ready + "/" + state.total + " · " + state.failed : "—",
        (state.kind == JobState.Kind.UNKNOWN ? "現在の状態は不明です。最後の記録: " : "")
            + PreviewPreparationJob.status(this));
  }

  private void feedback(StatusView.Symbol state, String text, Runnable action, String label) {
    StatusFeedback.show(this, state, text, action, label);
  }

  private boolean refreshPhotoCells(List<PhotoRepository.Photo> prior) {
    if (prior.size() != photos.size() || grid.isLayoutRequested()) return false;
    int changed = 0;
    for (int row = 0; row < grid.getChildCount(); row++) {
      int index = grid.getFirstVisiblePosition() + row - grid.getHeaderViewsCount();
      if (index < 0) continue;
      if (!(grid.getChildAt(row) instanceof LinearLayout line)) return false;
      for (int col = 0; col < line.getChildCount(); col++) {
        int pos = index * line.getChildCount() + col;
        if (pos >= displayed.size()) break;
        if (!(line.getChildAt(col) instanceof ThumbnailCell cell)) return false;
        for (int member : displayed.get(pos)) {
          if (samePhoto(prior.get(member), photos.get(member))) continue;
          var before = prior.get(member);
          var after = photos.get(member);
          if (!before.uri.equals(after.uri)) {
            var identity =
                before.movedIdentity != null
                    ? before.movedIdentity
                    : EarlyGallery.movedSource(before);
            if (identity == null || !identity.equals(after.movedIdentity)) return false;
          }
          adapter.getView(pos, cell, line);
          changed++;
          break;
        }
      }
    }
    DiagnosticLog.event("screen.grid_patch", 0, "count", changed);
    return true;
  }

  private final class GalleryAdapter extends BaseAdapter {
    public int getCount() {
      return displayed.size();
    }

    public Object getItem(int p) {
      return photos.get(displayed.get(p).get(0));
    }

    public long getItemId(int p) {
      return p;
    }

    public View getView(int position, View recycled, android.view.ViewGroup parent) {
      RankingStore.Snapshot snapshot = displayedRanks;
      ThumbnailCell cell =
          recycled instanceof ThumbnailCell
              ? (ThumbnailCell) recycled
              : new ThumbnailCell(MainActivity.this);
      cell.fixedHeight = dp(PHOTO_TILE_HEIGHT_DP);
      ImageView image = cell.image;
      List<Integer> members = displayed.get(position);
      int representative = members.get(0);
      if (members.size() > 1)
        try {
          Set<String> saved = stars(snapshot, members);
          if (!saved.isEmpty())
            for (int member : members)
              if (saved.contains(photos.get(member).selectionId())) {
                representative = member;
                break;
              }
        } catch (Exception ignored) {
        }
      PhotoRepository.Photo p = photos.get(representative);

      cell.setContentDescription(
          p.name
              + "、"
              + (p.isVideo() ? "動画、" : "")
              + p.cameraGroup()
              + (p.isArchived() ? "、クラウド" : "、端末")
              + (members.size() > 1 ? "、連写" + members.size() + "枚" : ""));
      cell.badges.selectionMode = selecting;
      cell.badges.photoSelection = true;
      cell.badges.burstSelection = selecting && burstMembers != null;
      cell.badges.selected = selecting && tileSelected(members);
      cell.badges.partial = false;
      if (selecting && !cell.badges.selected)
        for (int member : members)
          if (selectedPhotos.contains(photos.get(member).uri.toString()))
            cell.badges.partial = true;
      cell.setSelected(cell.badges.selected || cell.badges.partial);
      int inset = cell.badges.selected ? dp(10) : 0;
      cell.setBackgroundColor(cell.badges.selected ? 0xff1e2b42 : 0xff22272a);
      image.setPadding(inset, inset, inset, inset);
      if (selecting)
        cell.setContentDescription(
            cell.getContentDescription()
                + (cell.badges.selected ? "、選択済み" : cell.badges.partial ? "、一部選択" : "、未選択"));
      cell.badges.shared(p.uri.toString(), historyFor(p));
      cell.setContentDescription(
          cell.getContentDescription() + ShareHistoryUi.description(cell.badges.shared));
      cell.badges.camera = "";
      cell.badges.video = p.isVideo();
      cell.badges.cloud = p.isArchived();
      cell.badges.count = members.size();
      cell.badges.rank = "";
      cell.badges.rankFailed = false;
      List<Integer> group = photoBundles.get(members.get(0));
      if (group != null && !p.isVideo()) {
        try {
          if (stars(snapshot, group).contains(p.selectionId())) {
            cell.badges.rank = "★";
            cell.setContentDescription(cell.getContentDescription() + "、セレクト済み");
          }
        } catch (Exception e) {
          rankReadDescription(cell, snapshot);
        }
      }
      cell.badges.failed = false;
      cell.badges.invalidate();
      scrollingThumbnailInto(
          image,
          p,
          400,
          success -> {
            cell.badges.failed = !success;
            cell.badges.invalidate();
            if (!success) cell.setContentDescription(cell.getContentDescription() + "、プレビューなし");
          });
      return cell;
    }
  }

  private void showPhoto(int position) {
    showPhoto(position, false);
  }

  private boolean returnToRanking;

  private static void rankReadDescription(ThumbnailCell cell, RankingStore.Snapshot snapshot) {
    boolean pending = snapshot.phase() == RankingStore.Phase.PENDING;
    cell.badges.rankFailed = !pending;
    cell.setContentDescription(
        cell.getContentDescription() + (pending ? "、セレクトを読み込み中" : "、セレクトを読み込めませんでした"));
  }

  private void singleBestAction(PhotoViewerUi viewer, PhotoRepository.Photo photo, int screen) {
    RankingStore store = rankingStore;
    SingleBestRecovery recovery = new SingleBestRecovery(viewer);
    final String key;
    try {
      key = photo.selectionId();
    } catch (IOException e) {
      Button retry =
          viewer.action("1位", "セレクト", "セレクトを読み込めませんでした。押すと再試行", () -> showPhoto(index, false));
      unknownStar(retry, false);
      recovery.show("セレクトを読み込めませんでした", "セレクトを読み直す", retry::performClick);
      return;
    }
    RankingStore.Snapshot[] shown = {null};
    List<Integer> group = photoBundles.getOrDefault(index, List.of(index));
    boolean[] chosen = {false}, loaded = {false}, busy = {false}, writeFailed = {false};
    Button button = viewer.action("1位", "セレクト", "セレクト", () -> {});
    Runnable refresh =
        () -> {
          if (busy[0]) return;
          RankingStore.Snapshot snapshot = store.snapshot();
          loaded[0] = false;
          if (snapshot.phase() == RankingStore.Phase.READY) {
            try {
              boolean latest = stars(snapshot, group).contains(key);
              shown[0] = snapshot;
              if (latest != chosen[0]) writeFailed[0] = false;
              chosen[0] = latest;
              loaded[0] = true;
            } catch (Exception ignored) {
            }
          }
          if (loaded[0]) {
            PhotoViewerUi.bestState(button, chosen[0], false, writeFailed[0], false);
            if (writeFailed[0]) recovery.show("セレクトを保存できませんでした", "保存を再試行", button::performClick);
            else recovery.hide();
          } else {
            writeFailed[0] = false;
            boolean pending = snapshot.phase() == RankingStore.Phase.PENDING;
            unknownStar(button, pending);
            if (pending) recovery.hide();
            else recovery.show("セレクトを読み込めませんでした", "セレクトを読み直す", button::performClick);
          }
        };
    refreshSingleBest = refresh;
    refresh.run();
    button.setOnClickListener(
        v -> {
          if (busy[0]) return;
          GalleryUi.feedback(v);
          if (!photo.recordsCurrent()) {
            if (generation == screen && detail) showPhoto(index, returnToRanking);
            rankChangedFeedback();
            return;
          }
          if (!loaded[0]) {
            store.retryLoad();
            refresh.run();
            return;
          }
          boolean expected = chosen[0];
          busy[0] = true;
          writeFailed[0] = false;
          recovery.hide();
          long request = DiagnosticLog.id();
          DiagnosticLog.event("ranking.single.start", request, "chosen", expected ? 0 : 1);
          PhotoViewerUi.bestState(button, expected, true, false, false);
          store
              .submitSelection(shown[0], List.of(key), !expected)
              .whenCompleteAsync(
                  (result, error) -> {
                    boolean saved = rankingAccepted(result, error);
                    if (saved) {
                      PhotoContentIndex.observe(photo);
                      PhotoContentIndex.changed(getApplicationContext());
                    }
                    DiagnosticLog.event(
                        saved ? "ranking.single.saved" : "ranking.single.failed", request);
                    if (isDestroyed() || isFinishing() || store != rankingStore) return;
                    busy[0] = false;
                    if (generation != screen || !detail) {
                      refreshSingleBest.run();
                      return;
                    }
                    boolean conflict = rankingReadConflict(result);
                    writeFailed[0] = !saved && !conflict;
                    refresh.run();
                    if (!loaded[0]) return;
                    if (conflict) {
                      button.announceForAccessibility("セレクトが変わりました。確認してからもう一度押してください");
                    } else if (saved && chosen[0] == !expected) {
                      button.announceForAccessibility(chosen[0] ? "セレクトしました" : "セレクトを解除しました");
                    }
                    rankingFrame(button, "ranking.single.frame", request);
                  },
                  main::post);
        });
  }

  private final class SingleBestRecovery {
    private final PhotoViewerUi viewer;
    private LinearLayout row;
    private TextView message;
    private Button retry;

    SingleBestRecovery(PhotoViewerUi viewer) {
      this.viewer = viewer;
    }

    void show(String explanation, String retryLabel, Runnable action) {
      if (row == null) {
        row = row();
        row.setPadding(dp(8), 0, 0, dp(4));
        message = PhotoListUi.text(MainActivity.this, "", 14, 20, 0xffffb4a8);
        message.setTag("viewer-ranking-recovery");
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        row.addView(message, new LinearLayout.LayoutParams(0, -2, 1));
        retry = LibraryUi.text(MainActivity.this, "", () -> {});
        retry.setTag("viewer-ranking-retry");
        retry.setMinimumHeight(dp(48));
        retry.setMinHeight(dp(48));
        row.addView(retry, new LinearLayout.LayoutParams(-2, -2));
        viewer.footer.addView(row, 0, new LinearLayout.LayoutParams(-1, -2));
      }
      if (!explanation.contentEquals(message.getText())) message.setText(explanation);
      if (!retryLabel.contentEquals(retry.getText())) retry.setText(retryLabel);
      retry.setOnClickListener(v -> action.run());
      row.setVisibility(View.VISIBLE);
    }

    void hide() {
      if (row != null) row.setVisibility(View.GONE);
    }
  }

  private void unknownStar(Button button, boolean pending) {
    PhotoViewerUi.bestState(button, false, pending, !pending, true);
    ((com.google.android.material.button.MaterialButton) button).setCheckable(false);

    button.setCompoundDrawables(
        null,
        StatusView.glyphDrawable(
            pending ? StatusView.Symbol.RUNNING : StatusView.Symbol.FAILED, dp(24), TEXT),
        null,
        null);
    button.setContentDescription(pending ? "セレクトを読み込み中" : "セレクトを読み込めませんでした。押すと再試行");
    button.setStateDescription(pending ? "セレクトを読み込み中" : "読み込み失敗");
  }

  private void showPhoto(int position, boolean fromRanking) {
    showPhoto(position, fromRanking, ViewerTrace.OTHER);
  }

  // Keep the viewer's target fixed. Rebind just its burst to the current record
  // references when opening or retrying, without replacing the gallery underneath it.
  private void rebindRecordKeys(int position) {
    if (position < 0 || position >= photos.size()) return;
    List<PhotoRepository.Photo> rebound = null;
    for (int member : photoBundles.getOrDefault(position, List.of(position))) {
      var photo = photos.get(member);
      if (photo.recordsCurrent()) continue;
      if (rebound == null) rebound = new ArrayList<>(photos);
      rebound.set(member, photo.withTaken(photo.taken));
    }
    if (rebound != null) {
      photos = rebound;
      rankCache.clear();
    }
  }

  private void showPhoto(int position, boolean fromRanking, String origin) {
    rebindRecordKeys(position);
    PhotoRepository.Photo photo =
        position >= 0 && position < photos.size() ? photos.get(position) : null;
    if (photo != null && GalleryRemount.pending(photo.uri)) {
      explainGalleryWait(position, true);
      return;
    }
    boolean video = photo != null && photo.isVideo();
    ViewerTrace trace = photo != null && !video ? ViewerTrace.open(origin) : null;
    watchRankings();
    OperationBreadcrumbs.record(Phase.VIEWER, Result.STARTED);
    DiagnosticLog.event("screen.photo", 0, "position", position);
    rememberGallery();
    if (photo == null) return;
    if (video) {
      endViewerTrace(ViewerTrace.SUPERSEDED);
      startActivity(
          new Intent(this, VideoActivity.class).setData(photo.uri).putExtra("name", photo.name));
      return;
    }
    endViewerTrace(ViewerTrace.SUPERSEDED);
    if (viewing != null) viewing.cancel(true);
    detail = true;
    rankingScreen = false;
    returnToRanking = fromRanking;
    index = position;
    activePreview = null;
    int token = advanceImageGeneration();
    base();
    viewerTrace = trace;
    root.setBackgroundColor(Color.BLACK);
    PhotoViewerUi viewer = new PhotoViewerUi(this, photo, true);
    root.addView(viewer, new LinearLayout.LayoutParams(-1, 0, 1));
    FrameLayout photoFrame = viewer.stage;
    ZoomImageView image = viewer.image;
    image.setOnLongClickListener(
        v -> {
          if (!detail || generation != token || !image.isAttachedToWindow()) return false;
          PhotoExifDialog.show(
              this,
              repository,
              photo,
              historyReads,
              () -> detail && generation == token && image.isAttachedToWindow());
          return true;
        });
    androidx.core.view.ViewCompat.replaceAccessibilityAction(
        image,
        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
            .ACTION_LONG_CLICK,
        "撮影情報を表示",
        (view, args) -> view.performLongClick());
    if (trace != null) viewerTraceImage = image;
    String photoDescription = image.getContentDescription().toString();
    refreshShareBadges =
        () -> {
          viewer.shared.items(historyFor(photo), historyAnimating);
          image.setContentDescription(
              photoDescription + ShareHistoryUi.description(historyFor(photo)));
        };
    refreshShareBadges.run();
    image.setPageListener(
        direction -> {
          if (!fromRanking) adjacentPhoto(direction);
        });
    StatusView loadStatus = new StatusView(this);
    loadStatus.asPhotoOverlay();
    viewer.status(loadStatus);
    loadStatus.begin("元のファイルを読み込んでいます");
    TextView model = label("", 16, TEXT), dimensions = label(photo.name, 11, MUTED);
    if (!fromRanking) {
      int within = burstMembers == null ? position : burstMembers.indexOf(position);
      int count = burstMembers == null ? photos.size() : burstMembers.size();
      if (burstMembers != null && within >= 0) {
        viewer.date.setText("連写　" + (within + 1) + " / " + count);
        viewer.date.setContentDescription(
            "連写 " + count + "枚中" + (within + 1) + "枚目、" + viewer.date.getContentDescription());
      }
      Button previous = viewer.action("前の写真", "前へ", "前の写真", () -> adjacentPhoto(-1));
      Button next = viewer.action("次の写真", "次へ", "次の写真", () -> adjacentPhoto(1));
      previous.setEnabled(adjacentPhotoPosition(-1) >= 0);
      next.setEnabled(adjacentPhotoPosition(1) >= 0);
    }
    if (!fromRanking) singleBestAction(viewer, photo, token);
    Button editPhoto = PhotoEditor.add(this, viewer, photo, actions);
    viewer.action("共有", "共有", "共有（元のファイルを共有します）", () -> shareMenu(photo));
    if (!fromRanking)
      viewer.action(
          "Nano Banana", "AI編集", "Nano Bananaで写真を編集", () -> NanoBananaUi.show(this, photo));
    viewer.action(
        "情報",
        "情報",
        "写真の情報",
        () -> {
          LinearLayout information = vertical();
          String[] storage = {"保存場所を確認しています。"};
          refreshShareInfo =
              () -> {
                information.removeAllViews();
                String metadata = model.getText() + "\n" + dimensions.getText() + "\n" + storage[0];
                information.addView(
                    ShareHistoryUi.information(
                        this, metadata, historyFor(photo), historyLoaded, historyReadFailed),
                    new LinearLayout.LayoutParams(-1, -2));
              };
          refreshShareInfo.run();
          AlertDialog dialog =
              new GalleryUi.Sheet(this)
                  .setTitle(photo.name)
                  .setView(information)
                  .setNeutralButton(
                      PhotoEditor.PICKER_ACTION,
                      (d, which) -> {
                        d.dismiss();
                        editPhoto.post(() -> editPhoto.performLongClick());
                      })
                  .setPositiveButton("閉じる", null)
                  .create();
          Future<?> locationRead =
              historyReads.submit(
                  () -> {
                    PhotoStorageLocation resolved = PhotoStorageLocation.resolve(this, photo);
                    String label =
                        resolved.kind() == PhotoStorageLocation.Kind.UNKNOWN
                            ? resolved.display()
                            : "保存場所　" + resolved.display();
                    if (!resolved.folder().isEmpty()) label += "\nフォルダ　" + resolved.folder();
                    String details = label;
                    main.post(
                        () -> {
                          if (!dialog.isShowing()
                              || isDestroyed()
                              || isFinishing()
                              || !detail
                              || token != generation) return;
                          storage[0] = details;
                          refreshShareInfo.run();
                        });
                  });
          dialog.setOnDismissListener(
              d -> {
                locationRead.cancel(true);
                refreshShareInfo = () -> {};
              });
          dialog.show();
          if (!historyLoaded || historyReadFailed) loadShareHistory();
        });
    if (fromRanking) {
      viewer.choose(
          () -> {
            if (!isCurrentCandidate(position)) return;
            boolean upper = Objects.equals(rankingMembers.get(ranking.upper()), position);
            saveRanking(candidateRank -> candidateRank.choose(upper));
          });
      View choose = viewer.footer.getChildAt(0);
      rankingActions.add(choose);
      rankingSaveIndicator(viewer.footer);
      refreshExpandedChoice =
          () -> {
            boolean current = isCurrentCandidate(position);
            choose.setVisibility(current ? View.VISIBLE : View.GONE);
            choose.setEnabled(current && !rankingBusy);
          };
      refreshExpandedChoice.run();
    }
    BooleanSupplier current = () -> !isDestroyed() && detail && token == generation;
    viewing =
        actions.submit(
            () ->
                ViewerPhotoLoad.read(
                    this,
                    repository,
                    photo,
                    main,
                    current,
                    new ViewerPhotoLoad.Display() {
                      @Override
                      public void preview(PhotoRepository.Preview preview, Bitmap bitmap) {
                        activePreview = preview;
                        image.setViewerBitmap(bitmap, false, trace, ViewerTrace.PREVIEW, current);
                        model.setText(preview.model);
                        dimensions.setText(photo.name);
                        loadStatus.companion(StatusView.Symbol.PREVIEW);
                        viewer.refreshStatus();
                        image.setStateDescription("プレビューを表示しています。元のファイルを読み込んでいます");
                      }

                      @Override
                      public void previewUnavailable() {
                        model.setText("");
                      }

                      @Override
                      public void original(PhotoRepository.Preview full, Bitmap high) {
                        loadStatus.companion(null);
                        loadStatus.finish();
                        viewer.refreshStatus();
                        image.setStateDescription("元のファイルを表示しています");
                        activePreview = full;
                        image.setViewerBitmap(high, true, trace, ViewerTrace.ORIGINAL, current);
                        model.setText(
                            full.model
                                .replace("RICOH IMAGING COMPANY, LTD.", "RICOH")
                                .replace("/25128PNA1G", ""));
                        dimensions.setText(
                            full.width
                                + " × "
                                + full.height
                                + (photo.isJpeg() ? "  ·  元のファイル" : "  ·  RAWファイル内のJPEG")
                                + "\n"
                                + photo.name);
                      }

                      @Override
                      public void originalUnavailable(boolean legacy) {
                        String failure =
                            activePreview == null
                                ? "写真を読み込めませんでした"
                                : "プレビューを表示しています。元のファイルを読み込めませんでした";
                        String action = legacy ? "復元方法" : "再試行";
                        Runnable recover =
                            legacy
                                ? () -> showLegacyRestoreGuidance("")
                                : () -> showPhoto(position, fromRanking);
                        if (activePreview == null) {
                          viewer.failed();
                          photoFrame.removeView(loadStatus);
                          LinearLayout recovery = new LinearLayout(MainActivity.this);
                          recovery.setTag("viewer-original-recovery");
                          recovery.setOrientation(LinearLayout.VERTICAL);
                          recovery.setGravity(Gravity.CENTER);
                          loadStatus.asPhotoFailure();
                          loadStatus.show(StatusView.Symbol.FAILED, failure);
                          recovery.addView(
                              loadStatus, new LinearLayout.LayoutParams(dp(32), dp(32)));
                          Button retry = button(action, recover);
                          retry.setContentDescription(failure + "。" + action);
                          retry.setTextSize(14);
                          retry.setPadding(dp(18), 0, dp(18), 0);
                          MaterialUi.outlined(retry);
                          if (!legacy) {
                            ActionIcon retryIcon =
                                new ActionIcon(
                                    "再試行", getResources().getDisplayMetrics().density * 20 / 26);
                            retryIcon.setBounds(0, 0, dp(20), dp(20));
                            retry.setCompoundDrawables(retryIcon, null, null, null);
                            retry.setCompoundDrawablePadding(dp(6));
                          }
                          recovery.addView(retry, new LinearLayout.LayoutParams(-2, dp(48)));
                          MaterialUi.outlined(retry);
                          LinearLayout.LayoutParams retryPosition =
                              (LinearLayout.LayoutParams) retry.getLayoutParams();
                          retryPosition.topMargin = dp(12);
                          retry.setLayoutParams(retryPosition);
                          photoFrame.addView(
                              recovery, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
                        } else
                          loadStatus.show(StatusView.Symbol.FAILED, "", failure, recover, action);
                        viewer.refreshStatus();
                        image.setStateDescription(failure);
                        if (activePreview == null) model.setText("");
                        dimensions.setText(photo.name);
                      }
                    },
                    trace));
  }

  private void endViewerTrace(String reason) {
    if (viewerTrace == null) return;
    if (viewerTraceImage != null) viewerTraceImage.finishViewerBind(reason);
    viewerTrace.endAll(reason);
    viewerTrace = null;
    viewerTraceImage = null;
  }

  private LibraryScreen libraryScreen() {
    return LibraryScreen.shown(
        albumHome, detail, rankingScreen, selecting, burstMembers != null, albumFolder != null);
  }

  public void onBackPressed() {
    DiagnosticLog.event("action.back", 0, "screen", "MainActivity");
    switch (libraryScreen()) {
      case RANKING -> leaveRanking();
      case SELECTION -> endSelection();
      case PHOTO -> {
        if (returnToRanking) returnToComparison();
        else gallery();
      }
      case BURST -> {
        burstMembers = null;
        gallery();
      }
      case ALBUM_PHOTOS -> returnLibraryRoot();
      case ALBUMS, ALL_PHOTOS -> super.onBackPressed();
    }
  }

  private void openRanking() {
    DiagnosticLog.event("screen.openRanking", 0);
    watchRankings();
    RankingStore.Snapshot snapshot = rankingStore.snapshot();
    try {
      Map<String, Integer> members = new HashMap<>();
      for (int member : burstMembers) members.put(photos.get(member).selectionId(), member);
      RankingStore.Burst basis = snapshot.burst(new ArrayList<>(members.keySet()));
      PhotoRanking displayed = displayRanking(basis);
      rankingMembers.clear();
      rankingMembers.putAll(members);
      rankingBasis = basis;
      ranking = displayed;
      rankingResultState = null;
      rankingResultFocus = null;
      showRanking();
    } catch (Exception e) {
      reportUnreadableRanking(snapshot, this::openRanking);
    }
  }

  private static PhotoRanking displayRanking(RankingStore.Burst basis) throws IOException {
    PhotoRanking displayed = basis.ranking();
    return displayed.journal.isEmpty() ? new PhotoRanking(displayed.ids, "B:") : displayed;
  }

  private boolean reconcileComparison(RankingStore.Snapshot snapshot) throws IOException {
    if (rankingBasis == null || rankingBusy) return false;
    RankingStore.Burst current = snapshot.burst(rankingBasis.ids());
    if (Objects.equals(current.storedJournal(), rankingBasis.storedJournal())) return false;
    ranking = displayRanking(current);
    rankingBasis = current;
    rankingResultState = null;
    rankingResultFocus = null;
    return true;
  }

  private void refreshComparison(RankingStore.Snapshot snapshot) {
    try {
      if (reconcileComparison(snapshot)) showRanking();
    } catch (IOException | IllegalArgumentException unreadable) {
      reportUnreadableRanking(snapshot, this::openRanking);
    }
  }

  private boolean isCurrentCandidate(int position) {
    return ranking != null
        && !ranking.done()
        && (Objects.equals(rankingMembers.get(ranking.upper()), position)
            || Objects.equals(rankingMembers.get(ranking.lower()), position));
  }

  private boolean refreshExpandedComparison(RankingStore.Snapshot snapshot, boolean writeFinished) {
    if (rankingBusy || rankingBasis == null) return false;
    try {
      boolean changed = reconcileComparison(snapshot);
      refreshExpandedChoice.run();
      if (changed || writeFinished || expandedRankUnavailable)
        rankingSaveStatus.setVisibility(View.GONE);
      expandedRankUnavailable = false;
      return true;
    } catch (IOException | IllegalArgumentException unreadable) {
      expandedRankUnavailable = true;
      for (View action : rankingActions) action.setEnabled(false);
      rankingMessage("セレクトを読み込めませんでした。戻って確認してください", true);
      return false;
    }
  }

  private void returnToComparison() {
    RankingStore.Snapshot snapshot = rankingStore.snapshot();
    try {
      reconcileComparison(snapshot);
      showRanking();
    } catch (IOException | IllegalArgumentException unreadable) {
      reportUnreadableRanking(snapshot, this::returnToComparison);
    }
  }

  private void saveRanking(UnaryOperator<PhotoRanking> change) {
    saveRanking(rankingBasis, ranking.journal, generation, change);
  }

  private void saveRanking(
      RankingStore.Burst basis,
      String displayedJournal,
      int screen,
      UnaryOperator<PhotoRanking> change) {
    if (rankingBusy || basis == null) return;
    if (screen != generation || basis != rankingBasis) {
      if (rankingScreen || detail && returnToRanking)
        rankingMessage("セレクトが変わりました。確認して選び直してください", false);
      return;
    }
    RankingStore store = rankingStore;
    List<String> members = basis.ids();
    rankingBusy = true;
    Map<View, Boolean> controls = new IdentityHashMap<>();
    for (View view : rankingActions) {
      controls.put(view, view.isEnabled());
      view.setEnabled(false);
    }
    TextView saveStatus = rankingSaveStatus;
    rankingMessage("セレクトを保存しています", false);
    store
        .submitBurst(basis, () -> change.apply(new PhotoRanking(members, displayedJournal)))
        .whenCompleteAsync(
            (result, error) -> {
              rankingBusy = false;
              if (isDestroyed() || isFinishing() || store != rankingStore) return;
              if (detail && returnToRanking && !rankingScreen) {
                if (refreshExpandedComparison(store.snapshot(), true)
                    && rankingBasis.ids().equals(members)) {
                  boolean saved = rankingAccepted(result, error);
                  if (rankingReadConflict(result)
                      || saved && !result.ranking().journal.equals(ranking.journal))
                    rankingMessage("セレクトが変わりました。戻って確認してください", false);
                  else if (!saved) rankingMessage("セレクトを保存できませんでした。もう一度選んでください", true);
                }
                return;
              }
              if (screen != generation || !rankingScreen) {
                if (rankingScreen && rankingBasis != null) {
                  RankingStore.Burst prior = rankingBasis;
                  refreshComparison(store.snapshot());
                  if (rankingBasis == prior) showRanking();
                }
                return;
              }
              if (saveStatus != null) saveStatus.setVisibility(View.GONE);
              controls.forEach(View::setEnabled);
              if (rankingAccepted(result, error) || rankingReadConflict(result)) {
                try {
                  RankingStore.Burst current = store.snapshot().burst(members);
                  ranking = displayRanking(current);
                  rankingBasis = current;
                  rankingResultState = null;
                  rankingResultFocus = null;
                  showRanking();
                  if (!rankingAccepted(result, error)
                      || !result.ranking().journal.equals(ranking.journal))
                    rankingMessage("セレクトが変わりました。確認して選び直してください", false);
                  return;
                } catch (IOException | IllegalArgumentException unreadable) {
                  rankingMessage("セレクトを読み込めませんでした。比較を開き直してください", true);
                  return;
                }
              }
              rankingMessage("セレクトを保存できませんでした。もう一度選んでください", true);
            },
            main::post);
  }

  private void rankingSaveIndicator(LinearLayout parent) {
    rankingSaveStatus = label("", 14, TEXT);
    rankingSaveStatus.setTag("ranking-save-status");
    rankingSaveStatus.setGravity(Gravity.CENTER);
    rankingSaveStatus.setPadding(dp(12), dp(4), dp(12), dp(4));
    rankingSaveStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    rankingSaveStatus.setVisibility(View.GONE);
    parent.addView(rankingSaveStatus, new LinearLayout.LayoutParams(-1, -2));
    if (rankingBusy) rankingMessage("セレクトを保存しています", false);
  }

  private void rankingMessage(String message, boolean failed) {
    if (rankingSaveStatus == null) return;
    rankingSaveStatus.setTextColor(failed ? 0xffffb4a8 : TEXT);
    rankingSaveStatus.setText(message);
    rankingSaveStatus.setVisibility(View.VISIBLE);
  }

  private void showRanking() {
    DiagnosticLog.event("screen.showRanking", 0);
    rememberGallery();
    if (viewing != null) viewing.cancel(true);
    detail = true;
    rankingScreen = true;
    int token = advanceImageGeneration();
    base();
    if (ranking.done()) {
      showRankingResult(token);
      return;
    }
    LinearLayout top = vertical();
    top.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
    top.setPadding(dp(16), 0, dp(16), 0);
    top.setMinimumHeight(dp(52));

    TextView sortHeading = label(ranking.done() ? "ソート結果" : "ソート", 17, TEXT);
    sortHeading.setAccessibilityHeading(true);
    sortHeading.setGravity(Gravity.CENTER);
    sortHeading.setIncludeFontPadding(false);
    sortHeading.setMinHeight(dp(22));
    sortHeading.setTypeface(
        android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    top.addView(sortHeading);
    TextView comparisonCount = label("比較 " + (ranking.decisions() + 1) + "回目", 12, MUTED);
    comparisonCount.setGravity(Gravity.CENTER);
    comparisonCount.setIncludeFontPadding(false);
    comparisonCount.setMinHeight(dp(16));
    top.addView(comparisonCount);
    rankingSaveIndicator(top);
    LinearLayout modes =
        RankingModes.create(
            this,
            ranking.bestOnly(),
            () -> changeRankingMode(true),
            () -> changeRankingMode(false));

    Button undo = button("直前の操作を取り消す", () -> saveRanking(PhotoRanking::undo));
    undo.setText("取り消し");
    undo.setEnabled(!rankingBusy && ranking.decisions() > 0);
    Button chooseA =
        GalleryUi.neutralPrimary(button("Aを選ぶ", () -> saveRanking(model -> model.choose(true))));
    Button chooseB =
        GalleryUi.neutralPrimary(button("Bを選ぶ", () -> saveRanking(model -> model.choose(false))));
    chooseA.setEnabled(false);
    chooseB.setEnabled(false);
    Button tie = button("同じ順位", () -> saveRanking(PhotoRanking::tie));
    tie.setEnabled(false);
    rankingActions.addAll(List.of(undo, chooseA, chooseB, tie));
    ViewGroup modeChoices = (ViewGroup) modes.getChildAt(0);
    for (int i = 0; i < modeChoices.getChildCount(); i++) {
      View modeChoice = modeChoices.getChildAt(i);
      modeChoice.setEnabled(!rankingBusy);
      rankingActions.add(modeChoice);
    }

    LinearLayout comparison = new LinearLayout(this);
    comparison.setBackgroundColor(Color.BLACK);
    ImageView[] candidates = new ImageView[2];
    double[] ratios = new double[2];
    Runnable arrange =
        () -> {
          if (ratios[0] <= 0
              || ratios[1] <= 0
              || comparison.getWidth() == 0
              || comparison.getHeight() == 0) return;
          tie.setEnabled(!rankingBusy && !ranking.bestOnly());
          chooseA.setEnabled(!rankingBusy);
          chooseB.setEnabled(!rankingBusy);
          boolean horizontal =
              ComparisonLayout.horizontal(
                  comparison.getWidth(), comparison.getHeight(), ratios[0], ratios[1]);
          int orientation = horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL;
          if (comparison.getTag() != null && comparison.getTag().equals(orientation)) return;
          comparison.setTag(orientation);
          comparison.setOrientation(orientation);
          for (ImageView image : candidates)
            image.setLayoutParams(
                new LinearLayout.LayoutParams(horizontal ? 0 : -1, horizontal ? -1 : 0, 1));
        };
    comparison.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> arrange.run());
    rankingCandidate(ranking.upper(), true, token, comparison, candidates, ratios, arrange);
    rankingCandidate(ranking.lower(), false, token, comparison, candidates, ratios, arrange);

    LinearLayout controls = vertical();
    controls.setPadding(dp(16), dp(10), dp(16), dp(20));
    RankingUi.action(chooseA, true, 52, 15, null);
    RankingUi.action(chooseB, true, 52, 15, null);
    RankingUi.choice(chooseA, "A");
    RankingUi.choice(chooseB, "B");
    RankingUi.add(
        controls,
        RankingUi.pair(
            this,
            RankingUi.countedChoice(this, chooseA, ranking.selectionCount(ranking.upper())),
            RankingUi.countedChoice(this, chooseB, ranking.selectionCount(ranking.lower()))),
        0);
    Button zoomA =
        RankingUi.action(
            button("Aを拡大", () -> showRankedPhoto(rankingMembers.get(ranking.upper()))),
            false,
            48,
            13,
            "拡大");
    Button zoomB =
        RankingUi.action(
            button("Bを拡大", () -> showRankedPhoto(rankingMembers.get(ranking.lower()))),
            false,
            48,
            13,
            "拡大");
    RankingUi.action(tie, false, 48, 13, "同じ順位");
    RankingUi.add(
        controls, RankingUi.zooms(this, zoomA, ranking.bestOnly() ? null : tie, zoomB), 8);
    modes.setPadding(0, 0, 0, 0);
    modes.setBackgroundColor(RankingUi.BG);
    RankingUi.add(controls, modes, 8);
    Button more = button("その他", this::rankingMenu);
    more.setEnabled(!rankingBusy);
    rankingActions.add(more);
    RankingUi.addDock(controls, RankingUi.dock(this, undo, more), 8);
    root.addView(
        new RankingUi.Screen(this, top, comparison, controls, false),
        new LinearLayout.LayoutParams(-1, 0, 1));
  }

  private void showRankingResult(int token) {
    ListView results = new ListView(this);
    results.setDivider(null);
    results.setDividerHeight(0);
    results.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
    results.setItemsCanFocus(true);
    results.addHeaderView(
        RankingResultUi.heading(this, ranking.ids.size(), ranking.bestOnly()), null, false);
    results.setAdapter(
        new android.widget.BaseAdapter() {
          public int getCount() {
            return 1;
          }

          public Object getItem(int p) {
            return ranking;
          }

          public long getItemId(int p) {
            return p;
          }

          public boolean isEnabled(int p) {
            return false;
          }

          public View getView(int p, View recycled, ViewGroup parent) {
            return RankingResultUi.body(
                MainActivity.this,
                ranking,
                id -> photos.get(rankingMembers.get(id)).name,
                (id, image, failed) -> {
                  PhotoRepository.Photo photo = photos.get(rankingMembers.get(id));
                  int edge = Math.max(1, image.getWidth());
                  images.execute(
                      () -> {
                        if (isDestroyed() || token != generation) return;
                        try {
                          PhotoRepository.Preview preview =
                              repository.preview(photo, () -> isDestroyed() || token != generation);
                          if (isDestroyed() || token != generation) return;
                          Bitmap bitmap = PhotoRepository.bitmap(preview, edge);
                          main.post(
                              () -> {
                                if (!isDestroyed() && token == generation)
                                  image.setImageBitmap(bitmap);
                                else bitmap.recycle();
                              });
                        } catch (Exception e) {
                          main.post(
                              () -> {
                                if (!isDestroyed() && token == generation) failed.run();
                              });
                        }
                      });
                },
                (id, target) -> {
                  rankingResultState = results.onSaveInstanceState();
                  rankingResultPosition = results.getFirstVisiblePosition();
                  rankingResultOffset =
                      results.getChildAt(0) == null ? 0 : results.getChildAt(0).getTop();
                  rankingResultFocus = (String) target.getTag();
                  rankingResultInputFocus = target.hasFocus();
                  rankingResultAccessibilityFocus = target.isAccessibilityFocused();
                  showRankedPhoto(rankingMembers.get(id));
                },
                MainActivity.this::confirmResort);
          }
        });
    root.addView(results, new LinearLayout.LayoutParams(-1, 0, 1));
    if (rankingResultState != null) results.onRestoreInstanceState(rankingResultState);
    results.post(
        () -> {
          if (rankingResultState != null) {
            results.setSelectionFromTop(rankingResultPosition, rankingResultOffset);
            results
                .getViewTreeObserver()
                .addOnPreDrawListener(
                    new ViewTreeObserver.OnPreDrawListener() {
                      public boolean onPreDraw() {
                        results.getViewTreeObserver().removeOnPreDrawListener(this);
                        View target =
                            rankingResultFocus == null
                                ? null
                                : results.findViewWithTag(rankingResultFocus);
                        if (target != null) {
                          if (rankingResultInputFocus) target.requestFocus();
                          if (rankingResultAccessibilityFocus)
                            target.performAccessibilityAction(
                                android.view.accessibility.AccessibilityNodeInfo
                                    .ACTION_ACCESSIBILITY_FOCUS,
                                null);
                        }
                        return true;
                      }
                    });
          }
        });
    int first = root.getChildCount();
    LinearLayout controls = vertical();
    Button share =
        RankingControls.action(
            this,
            "共有",
            true,
            () -> {
              selecting = true;
              bestOnly = true;
              leaveRanking();
            });
    share.setCompoundDrawables(null, null, null, null);
    controls.addView(share, new LinearLayout.LayoutParams(-1, -2));
    Button mode =
        RankingControls.action(
            this,
            ranking.bestOnly() ? "すべての順位を決める" : "1位を決める",
            false,
            () -> changeRankingMode(!ranking.bestOnly()));
    mode.setText(ranking.bestOnly() ? "すべての順位を決める" : "1位を決める");
    mode.setEnabled(!rankingBusy);
    controls.addView(mode, new LinearLayout.LayoutParams(-1, -2));
    rankingSaveIndicator(controls);
    Button undo =
        RankingControls.dockButton(this, "直前の操作を取り消す", () -> saveRanking(PhotoRanking::undo));
    undo.setText("取り消し");
    undo.setEnabled(!rankingBusy && ranking.decisions() > 0);
    controls.addView(RankingControls.dock(this, undo));
    rankingActions.addAll(List.of(undo, mode));
    RankingControls.gaps(controls);
    root.addView(controls);
    RankingControls.footer(root, first);
  }

  private void confirmResort() {
    if (rankingBusy) return;
    RankingStore.Burst basis = rankingBasis;
    String journal = ranking.journal, mode = ranking.bestOnly() ? "B:" : "A:";
    int screen = generation;
    new GalleryUi.Sheet(this)
        .setTitle("この連写を再ソートしますか？")
        .setMessage("この連写の選択履歴を消して、最初から比較します。写真は変更しません。")
        .setPositiveButton(
            "再ソート",
            (dialog, which) ->
                saveRanking(basis, journal, screen, model -> new PhotoRanking(model.ids, mode)))
        .setNegativeButton("キャンセル", null)
        .show();
  }

  private void changeRankingMode(boolean best) {
    if (rankingBusy || ranking.bestOnly() == best) return;
    RankingStore.Burst basis = rankingBasis;
    String journal = ranking.journal;
    int screen = generation;
    new GalleryUi.Sheet(this)
        .setTitle("ソート方式を変更しますか？")
        .setMessage("この連写の結果と途中の判断を置き換え、最初から比較します。")
        .setPositiveButton(
            "変更",
            (d, w) ->
                saveRanking(
                    basis,
                    journal,
                    screen,
                    model -> new PhotoRanking(model.ids, best ? "B:" : "A:")))
        .setNegativeButton("キャンセル", null)
        .show();
  }

  private void rankingMenu() {
    new GalleryUi.Sheet(this)
        .setItems(
            new String[] {"再ソート"},
            (d, choice) -> {
              confirmResort();
            })
        .show();
  }

  private void showRankedPhoto(int member) {
    showPhoto(member, true);
  }

  private void rankingCandidate(
      String key,
      boolean upper,
      int token,
      LinearLayout comparison,
      ImageView[] candidates,
      double[] ratios,
      Runnable arrange) {
    PhotoRepository.Photo photo = photos.get(rankingMembers.get(key));
    ComparisonPhotoView image =
        new ComparisonPhotoView(this, upper ? "A" : "B", photo.name, ranking.selectionCount(key));
    image.setOnClickListener(
        v -> {
          if (rankingScreen && token == generation && ratios[0] > 0 && ratios[1] > 0) {
            GalleryUi.feedback(v);
            saveRanking(model -> model.choose(upper));
          }
        });
    image.setOnLongClickListener(
        v -> {
          if (token == generation) showRankedPhoto(rankingMembers.get(key));
          return true;
        });
    image.setEnabled(false);
    candidates[upper ? 0 : 1] = image;
    rankingActions.add(image);
    comparison.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
    images.execute(
        () -> {
          try {
            Bitmap bitmap = PhotoRepository.bitmap(repository.preview(photo), 1600);
            main.post(
                () -> {
                  if (isDestroyed() || token != generation) {
                    bitmap.recycle();
                    return;
                  }
                  image.setImageBitmap(bitmap);
                  image.loaded();
                  ratios[upper ? 0 : 1] = (double) bitmap.getWidth() / bitmap.getHeight();
                  if (ratios[0] > 0 && ratios[1] > 0) {
                    arrange.run();
                    for (ImageView candidate : candidates) candidate.setEnabled(!rankingBusy);
                  }
                });
          } catch (Exception e) {
            main.post(
                () -> {
                  if (!isDestroyed() && token == generation) {
                    image.failed();
                    feedback(
                        StatusView.Symbol.FAILED,
                        "写真を読み込めませんでした。一覧へ戻って開き直してください。",
                        this::leaveRanking,
                        "一覧へ");
                  }
                });
          }
        });
  }

  private void shareMenu(PhotoRepository.Photo photo) {
    shareMenu(List.of(photo));
  }

  private Dialog shareDialog;

  private void shareMenu(List<PhotoRepository.Photo> selection) {
    shareMenu(selection, rankingStore.snapshot(), () -> true);
  }

  private void shareMenu(
      List<PhotoRepository.Photo> selection,
      RankingStore.Snapshot snapshot,
      BooleanSupplier validSelection) {
    List<PhotoRepository.Photo> frozen = List.copyOf(selection);
    Set<String> best = new HashSet<>();
    // Selection holds the gallery objects. Preserve indexOf's first match without
    // rescanning the whole library for each member of a large selection.
    Map<PhotoRepository.Photo, Integer> positions = new IdentityHashMap<>();
    if (frozen.size() > 1) {
      for (PhotoRepository.Photo photo : frozen) positions.put(photo, -1);
      int next = 0;
      for (PhotoRepository.Photo photo : photos) positions.replace(photo, -1, next++);
    }
    int e2 = 0, legacy = 0;
    for (PhotoRepository.Photo photo : frozen) {
      if (E2Cleanup.archived(photo.uri)) e2++;
      else if (photo.isArchived()) legacy++;
      int index = frozen.size() == 1 ? photos.indexOf(photo) : positions.get(photo);
      List<Integer> group = photoBundles.get(index);
      if (group != null && snapshot.phase() == RankingStore.Phase.READY)
        try {
          if (!photo.isVideo() && stars(snapshot, group).contains(photo.selectionId()))
            best.add(photo.uri.toString());
        } catch (Exception ignored) {
        }
    }
    ShareUi.Menu menu =
        new ShareUi.Menu(
            this,
            frozen,
            ShareTargets.load(this),
            e2,
            best,
            (raw, target) -> export(frozen, raw, target, validSelection));
    if (legacy > 0) menu.archiveNotice(e2, legacy);
    capacityMenu = menu;
    menu.capacity(shareCapacity.request(frozen));
    shareDialog = menu;
    menu.setOnDismissListener(
        d -> {
          if (capacityMenu == menu) capacityMenu = null;
          for (ImageView image : menu.previews)
            if (image.getTag() instanceof ImageLoad) ((ImageLoad) image.getTag()).cancelled = true;
        });
    menu.show();
    for (int i = 0; i < menu.previews.size(); i++)
      previewInto(menu.previews.get(i), menu.previewPhotos.get(i), dp(52));
  }

  private void export(
      List<PhotoRepository.Photo> selection, boolean raw, ShareTargets.Target target) {
    export(selection, raw, target, () -> true);
  }

  private void export(
      List<PhotoRepository.Photo> selection,
      boolean raw,
      ShareTargets.Target target,
      BooleanSupplier validSelection) {
    if (shareProgress != null && shareProgress.isShowing()) return;
    if (!validSelection.getAsBoolean()) {
      shareSelectionChanged();
      return;
    }
    OperationBreadcrumbs.record(Phase.SHARE_PREPARE, Result.STARTED);
    final int attempt = ++shareAttempt;
    shareProgress =
        new ShareUi.Preparing(
            this,
            selection.size(),
            raw,
            () -> {
              if (attempt != shareAttempt) return;
              shareAttempt++;
              OperationBreadcrumbs.record(Phase.SHARE_PREPARE, Result.CANCELLED);
              if (sharing != null) sharing.cancel(true);
              feedback(StatusView.Symbol.CANCELLED, "共有の準備を中止しました", null, "");
            });
    shareProgress.show();
    sharing =
        actions.submit(
            () -> {
              try {
                SharePreparation.Result prepared = sharePreparation.prepare(selection, raw);
                OperationBreadcrumbs.record(Phase.SHARE_PREPARE, Result.SUCCEEDED);
                ArrayList<Uri> uris = new ArrayList<>();
                for (File file : prepared.files)
                  uris.add(Uri.parse("content://jp.nano.rawgallery.share/" + file.getName()));
                ArrayList<String> historyKeys = new ArrayList<>();
                for (PhotoRepository.Photo photo : selection) {
                  PhotoContentIndex.observe(photo);
                  historyKeys.add(photo.historyId());
                }
                final String historySession =
                    ShareHistoryReceiver.begin(
                        getApplicationContext(), historyKeys, System.currentTimeMillis());
                String type = prepared.mimeType;
                String action = uris.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE;
                main.post(
                    () -> {
                      shareCapacity.observed(prepared.jpegSizes);
                      if (isDestroyed() || attempt != shareAttempt) {
                        ShareHistoryReceiver.cancelLater(getApplicationContext(), historySession);
                        return;
                      }
                      shareProgress.dismiss();
                      if (!validSelection.getAsBoolean()) {
                        ShareHistoryReceiver.cancelLater(getApplicationContext(), historySession);
                        shareSelectionChanged();
                        return;
                      }
                      ShareHandoff.Outcome outcome =
                          ShareHandoff.launch(
                              this,
                              uris,
                              action,
                              type,
                              selection.size(),
                              target,
                              historySession,
                              validSelection,
                              this::shareSelectionChanged);
                      switch (outcome) {
                        case LAUNCHED, SELECTION_CHANGED -> {}
                        case UNSUPPORTED ->
                            feedback(
                                StatusView.Symbol.FORMAT,
                                "この共有先は選んだ画像形式に対応していません。共有先の形式を変更してください。",
                                this::editTargets,
                                "共有先の設定");
                        case NO_APP ->
                            feedback(
                                StatusView.Symbol.NO_APP,
                                "共有先が見つかりません。共有先の設定を変更してください。",
                                this::editTargets,
                                "共有先の設定");
                      }
                    });
              } catch (Exception e) {
                main.post(
                    () -> {
                      if (isDestroyed() || attempt != shareAttempt) return;
                      shareProgress.dismiss();
                      if (e instanceof SharePreparation.CapacityException) {
                        OperationBreadcrumbs.record(Phase.SHARE_PREPARE, Result.REJECTED);
                        SharePreparation.CapacityException limit =
                            (SharePreparation.CapacityException) e;
                        shareCapacity.observed(limit.jpegSizes);
                        if (selecting) updateSelection();
                        ShareCapacityChecks.Snapshot capacity = shareCapacity.snapshot(selection);
                        ShareCapacity.Result other = raw ? capacity.jpeg : capacity.original;
                        shareDialog =
                            new ShareUi.OverLimit(
                                this,
                                selection.size(),
                                raw,
                                limit.bytes,
                                other.actionable()
                                    ? () -> export(selection, !raw, null, validSelection)
                                    : null);
                        shareDialog.show();
                        return;
                      }
                      if (e instanceof ShareSourceRevision.Changed) {
                        OperationBreadcrumbs.record(Phase.SHARE_PREPARE, Result.REJECTED);
                        showChangedShareSource();
                        return;
                      }
                      if (e instanceof OriginalCache.LegacyOriginalUnavailable) {
                        OperationBreadcrumbs.failure(Phase.SHARE_PREPARE, Result.UNAVAILABLE);
                        showLegacyRestoreGuidance(selection.size() + "枚の選択は保持されています。\n");
                        return;
                      }
                      OperationBreadcrumbs.failure(Phase.SHARE_PREPARE, Result.FAILED);
                      shareDialog =
                          new ShareUi.Failure(
                              this,
                              selection.size(),
                              raw,
                              selection.size()
                                  + "枚の選択は保持されています。共有を準備できませんでした。空き容量・通信・読み取り許可を確認してください。",
                              () -> export(selection, raw, target, validSelection));
                      shareDialog.show();
                    });
              }
            });
  }

  private void showLegacyRestoreGuidance(String prefix) {
    new GalleryUi.Sheet(this)
        .setTitle("元のファイルの復元")
        .setMessage(prefix + OriginalCache.LegacyOriginalUnavailable.GUIDANCE)
        .setPositiveButton(
            "IDrive e2を開く",
            (dialog, which) -> startActivity(new Intent(this, E2SyncActivity.class)))
        .setNegativeButton("閉じる", null)
        .show();
  }

  private void editTargets() {
    DiagnosticLog.event("screen.editTargets", 0);
    targets = ShareTargets.load(this);
    List<String> options = new ArrayList<>();
    for (int i = 0; i < targets.size(); i++) {
      ShareTargets.Target t = targets.get(i);
      options.add((i + 1) + ". " + t.label + "  /  " + (t.raw ? "元のファイル" : "JPEG画像"));
    }
    options.add("＋ 共有先を追加");
    new GalleryUi.Sheet(this)
        .setTitle("共有先と並び順")
        .setItems(
            options.toArray(new String[0]),
            (d, i) -> {
              if (i == targets.size()) addTarget();
              else editTarget(i);
            })
        .setNegativeButton("閉じる", null)
        .show();
  }

  private void editTarget(int index) {
    ShareTargets.Target t = targets.get(index);
    new GalleryUi.Sheet(this)
        .setTitle(t.label)
        .setItems(
            new String[] {"JPEGで共有", "元の形式で共有", "一つ上へ移動", "一つ下へ移動", "登録を外す"},
            (d, choice) -> {
              if (choice == 0) t.raw = false;
              if (choice == 1) t.raw = true;
              if (choice == 2 && index > 0) Collections.swap(targets, index, index - 1);
              if (choice == 3 && index + 1 < targets.size())
                Collections.swap(targets, index, index + 1);
              if (choice == 4) targets.remove(index);
              ShareTargets.save(this, targets);
              editTargets();
            })
        .setNegativeButton("キャンセル", (d, w) -> editTargets())
        .setOnCancelListener(d -> editTargets())
        .show();
  }

  private void addTarget() {
    PackageManager pm = getPackageManager();
    LinkedHashMap<String, ResolveInfo> apps = new LinkedHashMap<>();
    for (String mime : RawFormats.mimeTypes())
      for (ResolveInfo r :
          pm.queryIntentActivities(new Intent(Intent.ACTION_SEND).setType(mime), 0)) {
        if (r.activityInfo.exported
            && r.activityInfo.enabled
            && !r.activityInfo.packageName.equals(getPackageName()))
          apps.put(
              new ComponentName(r.activityInfo.packageName, r.activityInfo.name).flattenToString(),
              r);
      }
    List<Map.Entry<String, ResolveInfo>> entries = new ArrayList<>(apps.entrySet());
    entries.sort(Comparator.comparing(e -> e.getValue().loadLabel(pm).toString()));
    String[] names = new String[entries.size()];
    for (int i = 0; i < entries.size(); i++)
      names[i] = entries.get(i).getValue().loadLabel(pm).toString();
    new GalleryUi.Sheet(this)
        .setTitle("登録するアプリ")
        .setItems(
            names,
            (d, i) -> {
              String component = entries.get(i).getKey();
              for (ShareTargets.Target t : targets)
                if (t.component.equals(component)) {
                  feedback(StatusView.Symbol.ALREADY, "登録済みです", null, "");
                  return;
                }
              targets.add(new ShareTargets.Target(component, names[i], false));
              ShareTargets.save(this, targets);
              editTargets();
            })
        .setNegativeButton("キャンセル", (d, w) -> editTargets())
        .setOnCancelListener(d -> editTargets())
        .show();
  }

  @Override
  protected void onPause() {
    EarlyDisplay.stop(earlyChanged);
    finishAlbumWait(AlbumAction.LEFT);
    albumForeground = false;
    if (watchingVolumes) {
      try {
        getSystemService(StorageManager.class).unregisterStorageVolumeCallback(albumVolumes);
      } catch (RuntimeException unavailable) {
        // The storage service may have disconnected.
      }
    }
    watchingVolumes = false;
    main.removeCallbacks(retryRemovableAlbums);
    rankingForeground = false;
    stopWatchingRankings();
    if (usbReceiverRegistered) {
      unregisterReceiver(usbChanges);
      usbReceiverRegistered = false;
    }
    jp.nano.rawgallery.camera.ImportProgress.INSTANCE.removeListener(cameraImportChanged);
    main.removeCallbacks(refreshCameraImportBand);
    historyForeground = false;
    getSharedPreferences(ShareHistoryReceiver.PREFS, 0)
        .unregisterOnSharedPreferenceChangeListener(historyChanges);
    super.onPause();
  }

  @Override
  public void onTrimMemory(int level) {
    super.onTrimMemory(level);
    if (DiagnosticApplication.shouldTrimBitmaps(level)) {
      synchronized (thumbs) {
        thumbCacheEpoch++;
        thumbs.evictAll();
      }
    }
  }

  protected void onDestroy() {
    endViewerTrace(ViewerTrace.DETACHED);
    stopWatchingRankings();
    mediaRefreshClosed = true;
    advanceImageGeneration();
    shareAttempt++;
    if (shareProgress != null) shareProgress.dismiss();
    if (shareDialog != null) shareDialog.dismiss();
    if (rankFilterSheet != null) rankFilterSheet.dismiss();
    getContentResolver().unregisterContentObserver(mediaObserver);
    main.removeCallbacks(mediaChanged);
    historyReads.shutdownNow();
    shareCapacity.close();
    scans.shutdownNow();
    burstFrames.shutdownNow();
    importedTiles.shutdownNow();
    images.shutdownNow();
    actions.shutdownNow();
    super.onDestroy();
  }
}
