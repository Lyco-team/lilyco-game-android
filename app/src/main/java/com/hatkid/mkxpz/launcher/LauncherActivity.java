package com.hatkid.mkxpz.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.hatkid.mkxpz.AppPaths;
import com.hatkid.mkxpz.MainActivity;
import com.hatkid.mkxpz.Prefs;
import com.hatkid.mkxpz.R;
import com.hatkid.mkxpz.Storage;
import com.hatkid.mkxpz.filemanager.FileManagerActivity;
import com.hatkid.mkxpz.fs.FileOps;
import com.hatkid.mkxpz.fs.FsEntry;
import com.hatkid.mkxpz.fs.LocalEntry;
import com.hatkid.mkxpz.fs.SafEntry;
import com.hatkid.mkxpz.fs.ZipUtil;
import com.hatkid.mkxpz.ui.BackHandler;
import com.hatkid.mkxpz.ui.SideDrawer;
import com.hatkid.mkxpz.ui.Ui;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Entry point: game library with a hamburger menu.
 *
 * Games can come from:
 *  - the traditional folder /storage/emulated/0/mkxp-z (needs storage permission)
 *  - a folder picked with the Storage Access Framework, copied into getFilesDir()/games
 *  - a ZIP file picked with SAF, extracted into getFilesDir()/games
 */
public class LauncherActivity extends Activity
{
    private static final int REQ_IMPORT_TREE = 601;
    private static final int REQ_IMPORT_ZIP = 602;
    private static final int REQ_EXPORT_TREE = 603;
    private static final int REQ_IMPORT_RTP = 604;

    private com.hatkid.mkxpz.bridge.Kernel mKernel;
    private SideDrawer mDrawer;
    private ListView mList;
    private LinearLayout mEmpty;
    private LinearLayout mPermissionCard;
    private final List<GameInfo> mGames = new ArrayList<>();
    private GamesAdapter mAdapter;
    private BackHandler mBack;
    private GameInfo mPendingExport;
    private GameInfo mPendingLaunch;

    @Override
    protected void onCreate(Bundle savedInstanceState)
    {
        super.onCreate(savedInstanceState);
        // Load the kernel before anything scans for games: detection, archives and
        // the boot report all come from it, and the Java reader is only a fallback.
        mKernel = com.hatkid.mkxpz.bridge.Kernel.load(this);
        if (mKernel != null) {
            GameInfo.useKernel(mKernel);
            com.hatkid.mkxpz.bridge.Kernel.note(this, "kernel ready: " + mKernel.describe());
        } else {
            com.hatkid.mkxpz.bridge.Kernel.note(this, "falling back to the Java reader");
        }
        buildUi();
        mBack = new BackHandler(this, () -> {
            if (mDrawer.isOpen()) {
                mDrawer.close();
                return true;
            }
            return false;
        });
        // First start: create the traditional folder when we may
        if (Storage.hasAccess(this))
            AppPaths.ensure(AppPaths.traditional());
    }

    @Override
    protected void onResume()
    {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy()
    {
        mBack.unregister();
        if (mKernel != null) {
            mKernel.close();
            mKernel = null;
        }
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed()
    {
        if (!mBack.handle())
            super.onBackPressed();
    }

    // ------------------------------------------------------------------ UI

    private void buildUi()
    {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.COLOR_BG);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = Ui.toolbar(this);
        View menu = Ui.iconButton(this, R.drawable.ic_menu, getString(R.string.menu));
        menu.setOnClickListener(v -> mDrawer.toggle());
        bar.addView(menu);
        bar.addView(Ui.toolbarTitle(this, getString(R.string.app_name)));
        View add = Ui.iconButton(this, R.drawable.ic_add, getString(R.string.add_game));
        add.setOnClickListener(v -> showAddDialog());
        bar.addView(add);
        View files = Ui.iconButton(this, R.drawable.ic_folder, getString(R.string.file_manager));
        files.setOnClickListener(v -> openFileManager(null));
        bar.addView(files);
        content.addView(bar);

        // Permission card for the traditional folder
        mPermissionCard = new LinearLayout(this);
        mPermissionCard.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        mPermissionCard.setPadding(p, p, p, p);
        mPermissionCard.setBackgroundColor(Ui.COLOR_SURFACE);
        TextView permText = Ui.text(this, getString(R.string.permission_card,
            AppPaths.traditional().getAbsolutePath()), 14, Ui.COLOR_TEXT);
        mPermissionCard.addView(permText);
        Button permBtn = Ui.flatButton(this, getString(R.string.grant_access));
        permBtn.setOnClickListener(v -> Storage.request(this));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.END;
        mPermissionCard.addView(permBtn, blp);
        content.addView(mPermissionCard);

        FrameLayout listBox = new FrameLayout(this);
        mList = new ListView(this);
        mList.setDivider(null);
        mAdapter = new GamesAdapter();
        mList.setAdapter(mAdapter);
        mList.setOnItemClickListener((AdapterView<?> parent, View view, int pos, long id) -> launch(mGames.get(pos)));
        mList.setOnItemLongClickListener((parent, view, pos, id) -> {
            showGameMenu(mGames.get(pos));
            return true;
        });
        listBox.addView(mList);

        mEmpty = new LinearLayout(this);
        mEmpty.setOrientation(LinearLayout.VERTICAL);
        mEmpty.setGravity(Gravity.CENTER);
        mEmpty.setPadding(Ui.dp(this, 32), 0, Ui.dp(this, 32), 0);
        TextView et = Ui.text(this, getString(R.string.no_games_title), 20, Ui.COLOR_TEXT);
        et.setGravity(Gravity.CENTER);
        mEmpty.addView(et);
        TextView eh = Ui.text(this, getString(R.string.no_games_help,
            AppPaths.traditional().getAbsolutePath()), 14, Ui.COLOR_TEXT_DIM);
        eh.setGravity(Gravity.CENTER);
        eh.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        mEmpty.addView(eh);
        Button downloadBtn = Ui.flatButton(this, getString(R.string.download_game));
        downloadBtn.setOnClickListener(v -> downloadGame());
        mEmpty.addView(downloadBtn);
        Button addBtn = Ui.flatButton(this, getString(R.string.add_game));
        addBtn.setOnClickListener(v -> showAddDialog());
        mEmpty.addView(addBtn);
        listBox.addView(mEmpty);
        content.addView(listBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(content);
        Ui.applySystemBarInsets(content);

        mDrawer = new SideDrawer(this);
        root.addView(mDrawer);
        buildDrawer();

        setContentView(root);
    }

    private void buildDrawer()
    {
        mDrawer.clearItems();
        mDrawer.addHeader(getString(R.string.app_name), getString(R.string.drawer_subtitle));
        mDrawer.addItem(R.drawable.ic_play, getString(R.string.games), this::refresh);
        mDrawer.addSection(getString(R.string.add_games));
        mDrawer.addItem(R.drawable.ic_archive, getString(R.string.download_game), this::downloadGame);
        mDrawer.addItem(R.drawable.ic_archive, getString(R.string.kuake_downloads), this::openKuakeDownloads);
        if (Build.VERSION.SDK_INT >= 21)
            mDrawer.addItem(R.drawable.ic_folder, getString(R.string.import_folder_saf), this::pickFolder);
        mDrawer.addItem(R.drawable.ic_zip_import, getString(R.string.import_zip), this::pickZip);
        mDrawer.addItem(R.drawable.ic_zip_import, getString(R.string.import_rtp), this::chooseRtp);
        mDrawer.addItem(R.drawable.ic_storage, getString(R.string.use_traditional_folder), this::useTraditional);
        mDrawer.addSection(getString(R.string.tools));
        mDrawer.addItem(R.drawable.ic_folder, getString(R.string.file_manager), () -> openFileManager(null));
        mDrawer.addItem(R.drawable.ic_settings, getString(R.string.settings), this::showSettings);
        mDrawer.addItem(R.drawable.ic_info, getString(R.string.about), this::showAbout);
    }

    private void refresh()
    {
        boolean access = Storage.hasAccess(this);
        mPermissionCard.setVisibility(access ? View.GONE : View.VISIBLE);
        new Thread(() -> {
            List<GameInfo> found = GameLibrary.scan(this, access);
            int byKernel = GameInfo.detectedByKernel();
            com.hatkid.mkxpz.bridge.Kernel.note(this,
                "scan found " + found.size() + " games, " + byKernel + " through the kernel");
            runOnUiThread(() -> {
                mGames.clear();
                mGames.addAll(found);
                mAdapter.notifyDataSetChanged();
                mEmpty.setVisibility(mGames.isEmpty() ? View.VISIBLE : View.GONE);
            });
        }, "mkxpz-scan").start();
    }

    private class GamesAdapter extends BaseAdapter
    {
        @Override public int getCount() { return mGames.size(); }
        @Override public Object getItem(int i) { return mGames.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent)
        {
            GameInfo g = mGames.get(position);
            LinearLayout row = new LinearLayout(LauncherActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int p = Ui.dp(LauncherActivity.this, 12);
            row.setPadding(Ui.dp(LauncherActivity.this, 16), p, p, p);
            row.setBackgroundResource(R.drawable.ripple_rect);

            ImageView icon = new ImageView(LauncherActivity.this);
            Bitmap bmp = gameIcon(g);
            if (bmp != null)
                icon.setImageBitmap(bmp);
            else
                icon.setImageResource(R.drawable.ic_play);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int s = Ui.dp(LauncherActivity.this, 48);
            row.addView(icon, new LinearLayout.LayoutParams(s, s));

            LinearLayout texts = new LinearLayout(LauncherActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(Ui.dp(LauncherActivity.this, 16), 0, 0, 0);
            TextView t = Ui.text(LauncherActivity.this, g.title, 17, Ui.COLOR_TEXT);
            t.setSingleLine(true);
            texts.addView(t);
            String src = g.source == GameInfo.Source.TRADITIONAL
                ? getString(R.string.source_traditional) : getString(R.string.source_internal);
            String sub = g.incomplete ? getString(R.string.import_incomplete) : g.description() + " · " + src;
            TextView st = Ui.text(LauncherActivity.this, sub, 13,
                g.incomplete ? 0xFFFF8A65 : Ui.COLOR_TEXT_DIM);
            texts.addView(st);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            return row;
        }
    }

    private final java.util.Map<String, Bitmap> mIcons = new java.util.HashMap<>();
    private final java.util.Set<String> mIconPending = new java.util.HashSet<>();

    private File iconCache(GameInfo g)
    {
        File dir = new File(getFilesDir(), "icons");
        if (!dir.isDirectory())
            dir.mkdirs();
        return new File(dir, g.id().replaceAll("[^A-Za-z0-9._-]", "_") + ".png");
    }

    /** icon.png next to the game, else the icon of its .exe (extracted once, cached as PNG). */
    private Bitmap gameIcon(GameInfo g)
    {
        String key = g.id();
        if (mIcons.containsKey(key))
            return mIcons.get(key);
        for (String c : new String[] {"icon.png", "Graphics/Icons/icon.png"}) {
            File f = new File(g.dir, c);
            if (f.isFile() && f.length() < 512 * 1024) {
                Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) {
                    mIcons.put(key, b);
                    return b;
                }
            }
        }
        File cache = iconCache(g);
        if (cache.isFile()) {
            Bitmap b = BitmapFactory.decodeFile(cache.getAbsolutePath());
            mIcons.put(key, b);
            return b;
        }
        if (mIconPending.add(key)) {
            new Thread(() -> {
                Bitmap found = null;
                for (File exe : ExeIcon.candidates(g.dir, g.title)) {
                    found = ExeIcon.extract(exe);
                    if (found != null) break;
                }
                if (found != null) {
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(cache)) {
                        found.compress(Bitmap.CompressFormat.PNG, 100, out);
                    } catch (Exception ignored) {}
                }
                final Bitmap b = found;
                runOnUiThread(() -> {
                    mIcons.put(key, b);
                    if (mAdapter != null)
                        mAdapter.notifyDataSetChanged();
                });
            }).start();
        }
        return null;
    }

    // ------------------------------------------------------------- Actions

    private void showAddDialog()
    {
        List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        labels.add(getString(R.string.download_game));
        actions.add(this::downloadGame);
        labels.add(getString(R.string.kuake_downloads));
        actions.add(this::openKuakeDownloads);
        if (Build.VERSION.SDK_INT >= 21) {
            labels.add(getString(R.string.import_folder_saf));
            actions.add(this::pickFolder);
        }
        labels.add(getString(R.string.import_zip));
        actions.add(this::pickZip);
        labels.add(getString(R.string.import_rtp));
        actions.add(this::chooseRtp);
        labels.add(getString(R.string.use_traditional_folder));
        actions.add(this::useTraditional);

        Ui.dialog(this).setTitle(R.string.add_game)
            .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
            .show();
    }

    private void pickFolder()
    {
        if (Build.VERSION.SDK_INT < 21) {
            Toast.makeText(this, R.string.saf_tree_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_IMPORT_TREE);
        } catch (Exception e) {
            Ui.error(this, getString(R.string.no_document_picker));
        }
    }

    private void pickZip()
    {
        pickZip(REQ_IMPORT_ZIP);
    }

    private void chooseRtp()
    {
        String[] versions = { "RPG Maker XP", "RPG Maker VX", "RPG Maker VX Ace" };
        Ui.dialog(this).setTitle(R.string.import_rtp)
            .setItems(versions, (d, which) -> pickZip(REQ_IMPORT_RTP + which + 1))
            .show();
    }

    private void pickZip(int request)
    {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
            "application/zip", "application/x-zip-compressed", "application/octet-stream"
        });
        try {
            startActivityForResult(i, request);
        } catch (Exception e) {
            Ui.error(this, getString(R.string.no_document_picker));
        }
    }

    private void useTraditional()
    {
        if (!Storage.hasAccess(this)) {
            Ui.dialog(this).setTitle(R.string.use_traditional_folder)
                .setMessage(getString(R.string.traditional_explain, AppPaths.traditional().getAbsolutePath()))
                .setPositiveButton(R.string.grant_access, (d, w) -> Storage.request(this))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
            return;
        }
        AppPaths.ensure(AppPaths.traditional());
        Ui.dialog(this).setTitle(R.string.use_traditional_folder)
            .setMessage(getString(R.string.traditional_ready, AppPaths.traditional().getAbsolutePath()))
            .setPositiveButton(android.R.string.ok, null)
            .show();
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data)
    {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == Storage.REQUEST_ALL_FILES) {
            if (Storage.hasAccess(this)) {
                AppPaths.ensure(AppPaths.traditional());
                if (mPendingLaunch != null) {
                    GameInfo g = mPendingLaunch;
                    mPendingLaunch = null;
                    launch(g);
                }
            }
            refresh();
            return;
        }

        if (resultCode != RESULT_OK || data == null || data.getData() == null)
            return;
        Uri uri = data.getData();

        if (requestCode == REQ_IMPORT_TREE && Build.VERSION.SDK_INT >= 21) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            importTree(uri);
        } else if (requestCode == REQ_IMPORT_ZIP) {
            importZip(uri);
        } else if (requestCode > REQ_IMPORT_RTP && requestCode <= REQ_IMPORT_RTP + 3) {
            unpackRtp(() -> getContentResolver().openInputStream(uri), requestCode - REQ_IMPORT_RTP, null);
        } else if (requestCode == REQ_EXPORT_TREE && Build.VERSION.SDK_INT >= 21 && mPendingExport != null) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            exportGame(mPendingExport, uri);
            mPendingExport = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults)
    {
        if (requestCode == Storage.REQUEST_LEGACY) {
            if (Storage.hasAccess(this)) {
                AppPaths.ensure(AppPaths.traditional());
                if (mPendingLaunch != null) {
                    GameInfo g = mPendingLaunch;
                    mPendingLaunch = null;
                    launch(g);
                }
            }
            refresh();
        }
    }

    /** Copies a SAF folder (picked by the user) into getFilesDir()/games. */
    private void importTree(Uri treeUri)
    {
        final SafEntry src;
        try {
            src = SafEntry.fromTree(this, treeUri);
        } catch (Exception e) {
            Ui.error(this, e.toString());
            return;
        }
        String name = AppPaths.sanitizeName(src.getName());
        final File dest = AppPaths.uniqueChild(AppPaths.games(this), name);

        runImport(getString(R.string.importing, src.getName()), dest, (ops) -> {
            List<FsEntry> top = src.list();
            ops.measure(top);
            LocalEntry dst = new LocalEntry(dest, dest);
            for (FsEntry e : top)
                ops.copy(e, dst, e.getName(), FileOps.Conflict.REPLACE);
        });
    }

    private void importZip(Uri zipUri)
    {
        String name = queryName(zipUri);
        if (name == null)
            name = "game.zip";
        if (name.toLowerCase().endsWith(".zip"))
            name = name.substring(0, name.length() - 4);
        final long total = querySize(zipUri);
        importArchive(name, total, () -> getContentResolver().openInputStream(zipUri));
    }

    /** Shared by the SAF ZIP picker and the one tap download. */
    private void importArchive(String name, final long total, ZipUtil.InputStreamFactory source)
    {
        final File dest = AppPaths.uniqueChild(AppPaths.games(this), AppPaths.sanitizeName(name));
        runImport(getString(R.string.extracting, name), dest, (ops) -> {
            final long[] last = {0};
            ZipUtil.extract(source, dest, new ZipUtil.Listener() {
                @Override public void onEntry(String entry, long bytes) {
                    long now = System.currentTimeMillis();
                    if (now - last[0] > 120) {
                        last[0] = now;
                        // compressed size is unknown here, uncompressed is usually bigger: clamp
                        runOnUiThread(() -> mProgress.update(entry, Math.min(bytes, total), total, 0, 0));
                    }
                }
                @Override public boolean isCancelled() { return ops.isCancelled(); }
            });
        });
    }

    // ------------------------------------------------------------ Download

    private void openKuakeDownloads()
    {
        String url = getString(R.string.kuake_download_url);
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException error) {
            Ui.dialog(this).setTitle(R.string.kuake_downloads).setMessage(url)
                .setPositiveButton(R.string.copy, (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.kuake_downloads), url));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        }
    }

    /**
     * The one tap install: downloads the published game archive into the cache
     * and imports it exactly like a picked ZIP, so a player never has to touch
     * a file manager, the all-files permission or the SAF picker.
     */
    private void downloadGame()
    {
        final String url = GameDownloader.url(this);
        Ui.dialog(this)
            .setTitle(R.string.download_game)
            .setMessage(getString(R.string.download_game_help) + "\n\n" + url)
            .setPositiveButton(R.string.download_game, (d, w) -> startDownload(url))
            .setNeutralButton(R.string.download_game_url, (d, w) ->
                Ui.askText(this, getString(R.string.download_game_url), url, "https://…", text -> {
                    GameDownloader.setUrl(this, text);
                    startDownload(text);
                }))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void startDownload(final String url)
    {
        final File cache = new File(getCacheDir(), "game-download.zip");
        if (cache.isFile() && !cache.delete())
            Log.w("mkxpz-launcher", "Cannot remove " + cache.getAbsolutePath());

        final Ui.Progress[] holder = new Ui.Progress[1];
        final boolean[] cancelled = {false};
        holder[0] = new Ui.Progress(this, getString(R.string.downloading, GameDownloader.archiveName(url)),
            () -> cancelled[0] = true);
        holder[0].show();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        new Thread(() -> {
            String error = null;
            try {
                GameDownloader.download(url, cache, new GameDownloader.Listener() {
                    private long last;

                    @Override public void progress(long done, long total) {
                        long now = System.currentTimeMillis();
                        if (now - last > 150) {
                            last = now;
                            runOnUiThread(() -> holder[0].update(GameDownloader.archiveName(url), done, total, 0, 0));
                        }
                    }

                    @Override public boolean isCancelled() { return cancelled[0]; }
                });
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String fError = error;
            runOnUiThread(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                holder[0].dismiss();
                if (cancelled[0]) {
                    //noinspection ResultOfMethodCallIgnored
                    cache.delete();
                    Toast.makeText(this, R.string.download_cancelled, Toast.LENGTH_SHORT).show();
                } else if (fError != null) {
                    //noinspection ResultOfMethodCallIgnored
                    cache.delete();
                    Ui.error(this, getString(R.string.download_failed, fError));
                } else {
                    installDownload(cache, GameDownloader.archiveName(url));
                }
            });
        }, "mkxpz-download").start();
    }

    private void installDownload(File archive, String name)
    {
        importArchive(name, archive.length(), () -> new java.io.FileInputStream(archive));
    }

    /**
     * Downloads the RPG Maker runtime package into the app storage.
     *
     * <p>It lands in {@code files/RTP/<name>}, which is where
     * {@link GameDownloader#rtpDir} looks after shared storage, so a package
     * the player copied to {@code /sdcard/mkxp-z/RTP} still wins.
     */
    private void downloadRtp(final int version)
    {
        final String url = GameDownloader.rtpUrl(version);
        if (url == null)
            return;
        final String name = GameDownloader.rtpName(version);
        final File cache = new File(getCacheDir(), "rtp-download.zip");
        //noinspection ResultOfMethodCallIgnored
        cache.delete();

        final Ui.Progress[] holder = new Ui.Progress[1];
        final boolean[] cancelled = {false};
        holder[0] = new Ui.Progress(this, getString(R.string.downloading, name),
            () -> cancelled[0] = true);
        holder[0].show();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        new Thread(() -> {
            String error = null;
            try {
                GameDownloader.download(url, cache, new GameDownloader.Listener() {
                    private long last;

                    @Override public void progress(long done, long total) {
                        long now = System.currentTimeMillis();
                        if (now - last > 150) {
                            last = now;
                            runOnUiThread(() -> holder[0].update(name, done, total, 0, 0));
                        }
                    }

                    @Override public boolean isCancelled() { return cancelled[0]; }
                });
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String fError = error;
            runOnUiThread(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                holder[0].dismiss();
                if (cancelled[0]) {
                    //noinspection ResultOfMethodCallIgnored
                    cache.delete();
                    Toast.makeText(this, R.string.download_cancelled, Toast.LENGTH_SHORT).show();
                } else if (fError != null) {
                    //noinspection ResultOfMethodCallIgnored
                    cache.delete();
                    Ui.error(this, getString(R.string.download_failed, fError));
                } else {
                    unpackRtp(() -> new java.io.FileInputStream(cache), version, cache);
                }
            });
        }, "mkxpz-rtp").start();
    }

    private void unpackRtp(ZipUtil.InputStreamFactory source, int version, File downloadedArchive)
    {
        File target = GameDownloader.rtpTarget(this, version);
        File stage = new File(getCacheDir(), "rtp-" + java.util.UUID.randomUUID());
        String name = GameDownloader.rtpName(version);
        runImport(getString(R.string.extracting, name), stage, ops -> {
            try {
                if (target.exists())
                    throw new java.io.IOException(getString(R.string.rtp_target_exists, name));
                File extracted = new File(stage, "package");
                ZipUtil.extract(source, extracted, new ZipUtil.Listener() {
                    @Override public void onEntry(String entry, long bytes) {}
                    @Override public boolean isCancelled() { return ops.isCancelled(); }
                });
                if (ops.isCancelled())
                    throw new FileOps.CancelledException();
                if (!new File(extracted, "Graphics").isDirectory()
                    || !new File(extracted, "Audio").isDirectory()
                    || GameInfo.looksLikeGame(extracted))
                    throw new java.io.IOException(getString(R.string.rtp_invalid_zip));
                if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs())
                    throw new java.io.IOException(getString(R.string.cannot_create, target.getParent()));
                if (!extracted.renameTo(target))
                    throw new java.io.IOException(getString(R.string.cannot_create, target.getAbsolutePath()));
            } finally {
                LocalEntry.deleteRecursive(stage);
                if (downloadedArchive != null)
                    downloadedArchive.delete();
            }
        }, false);
    }

    private interface ImportJob
    {
        void run(FileOps ops) throws Exception;
    }

    private Ui.Progress mProgress;

    private void runImport(String title, File dest, ImportJob job)
    {
        runImport(title, dest, job, true);
    }

    /**
     * Runs an extraction into {@code dest}.
     *
     * <p>{@code expectGame} is false for archives that are not games — the
     * runtime package is one — so finishing one does not ask whether the
     * player really meant to install something without a {@code Game.ini}.
     */
    private void runImport(String title, File dest, ImportJob job, boolean expectGame)
    {
        if (!dest.mkdirs() && !dest.isDirectory()) {
            Ui.error(this, getString(R.string.cannot_create, dest.getAbsolutePath()));
            return;
        }
        final File marker = new File(dest, ".mkxpz-importing");
        try {
            //noinspection ResultOfMethodCallIgnored
            marker.createNewFile();
        } catch (Exception ignored) {}

        final FileOps[] holder = new FileOps[1];
        mProgress = new Ui.Progress(this, title, () -> {
            if (holder[0] != null)
                holder[0].cancel();
        });
        holder[0] = new FileOps((cur, done, total, fd, ft) ->
            runOnUiThread(() -> mProgress.update(cur, done, total, fd, ft)));
        mProgress.show();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        new Thread(() -> {
            Exception error = null;
            try {
                job.run(holder[0]);
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
                if (expectGame)
                    flattenSingleSubfolder(dest);
            } catch (Exception e) {
                error = e;
            }
            final Exception fError = error;
            runOnUiThread(() -> {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                mProgress.dismiss();
                if (fError instanceof FileOps.CancelledException) {
                    LocalEntry.deleteRecursive(dest);
                    Toast.makeText(this, R.string.cancelled, Toast.LENGTH_SHORT).show();
                } else if (fError != null) {
                    Ui.error(this, getString(R.string.import_failed, String.valueOf(fError.getMessage())));
                } else if (expectGame && GameInfo.detect(dest, GameInfo.Source.INTERNAL) == null) {
                    Ui.dialog(this).setTitle(R.string.not_a_game_title)
                        .setMessage(R.string.not_a_game_message)
                        .setPositiveButton(R.string.keep, null)
                        .setNegativeButton(R.string.delete, (d, w) -> {
                            LocalEntry.deleteRecursive(dest);
                            refresh();
                        })
                        .show();
                } else {
                    Toast.makeText(this, expectGame ? R.string.import_done : R.string.rtp_installed,
                        Toast.LENGTH_SHORT).show();
                }
                refresh();
            });
        }, "mkxpz-import").start();
    }

    /** If the user picked the parent of the game folder, use the game folder itself. */
    private static void flattenSingleSubfolder(File dest)
    {
        if (GameInfo.looksLikeGame(dest))
            return;
        File[] children = dest.listFiles();
        if (children == null)
            return;
        File only = null;
        for (File c : children) {
            if (c.getName().startsWith("."))
                continue;
            if (only != null || !c.isDirectory())
                return;
            only = c;
        }
        if (only == null || !GameInfo.looksLikeGame(only))
            return;
        File[] inner = only.listFiles();
        if (inner == null)
            return;
        for (File f : inner)
            //noinspection ResultOfMethodCallIgnored
            f.renameTo(new File(dest, f.getName()));
        //noinspection ResultOfMethodCallIgnored
        only.delete();
    }

    private String queryName(Uri uri)
    {
        try (android.database.Cursor c = getContentResolver().query(uri,
            new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst())
                return c.getString(0);
        } catch (Exception ignored) {}
        return uri.getLastPathSegment();
    }

    private long querySize(Uri uri)
    {
        try (android.database.Cursor c = getContentResolver().query(uri,
            new String[] {android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0))
                return c.getLong(0);
        } catch (Exception ignored) {}
        return 0;
    }

    /** Runs the game analyzer in the background and shows its summary. */
    private void showAnalysis(GameInfo g, boolean force)
    {
        new Thread(() -> {
            org.json.JSONObject a = com.hatkid.mkxpz.analyzer.GameAnalyzer.loadOrAnalyze(this, g.dir, g.id(), force);
            String text = com.hatkid.mkxpz.analyzer.GameAnalyzer.summary(a) + "\n\n"
                + getString(R.string.analysis_saved, com.hatkid.mkxpz.analyzer.GameAnalyzer.fileFor(this, g.id()).getAbsolutePath())
                + "\n\nmkxpz-compat.json → " + g.dir.getAbsolutePath();
            runOnUiThread(() -> Ui.dialog(this).setTitle(g.title).setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.analysis_reanalyze, (d, w) -> showAnalysis(g, true))
                .show());
        }).start();
    }

    private void showGameMenu(GameInfo g)
    {
        List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        labels.add(getString(R.string.play));
        actions.add(() -> launch(g));
        labels.add(getString(R.string.open_in_file_manager));
        actions.add(() -> openFileManager(g.dir));
        labels.add(getString(R.string.game_analysis));
        actions.add(() -> showAnalysis(g, false));
        if (g.source == GameInfo.Source.TRADITIONAL) {
            labels.add(getString(R.string.copy_to_internal));
            actions.add(() -> copyToInternal(g));
        }
        if (Build.VERSION.SDK_INT >= 21) {
            labels.add(getString(R.string.export_saf));
            actions.add(() -> {
                mPendingExport = g;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(i, REQ_EXPORT_TREE);
            });
        }
        if (g.source == GameInfo.Source.INTERNAL) {
            labels.add(getString(R.string.rename));
            actions.add(() -> Ui.askText(this, getString(R.string.rename), g.dir.getName(), null, name -> {
                File target = new File(g.dir.getParentFile(), AppPaths.sanitizeName(name));
                if (target.exists() || !g.dir.renameTo(target))
                    Ui.error(this, getString(R.string.rename_failed));
                refresh();
            }));
            labels.add(getString(R.string.delete));
            actions.add(() -> Ui.confirm(this, getString(R.string.delete),
                getString(R.string.delete_game_confirm, g.title), () -> {
                    new Thread(() -> {
                        LocalEntry.deleteRecursive(g.dir);
                        runOnUiThread(this::refresh);
                    }).start();
                }));
        }
        Ui.dialog(this).setTitle(g.title)
            .setItems(labels.toArray(new String[0]), (d, w) -> actions.get(w).run())
            .show();
    }

    private void copyToInternal(GameInfo g)
    {
        final File dest = AppPaths.uniqueChild(AppPaths.games(this), AppPaths.sanitizeName(g.dir.getName()));
        runImport(getString(R.string.copying, g.title), dest, ops -> {
            LocalEntry src = new LocalEntry(g.dir, g.dir);
            List<FsEntry> top = src.list();
            ops.measure(top);
            LocalEntry dst = new LocalEntry(dest, dest);
            for (FsEntry e : top)
                ops.copy(e, dst, e.getName(), FileOps.Conflict.REPLACE);
        });
    }

    private void exportGame(GameInfo g, Uri treeUri)
    {
        final SafEntry target;
        try {
            target = SafEntry.fromTree(this, treeUri);
        } catch (Exception e) {
            Ui.error(this, e.toString());
            return;
        }
        final FileOps ops = new FileOps((cur, done, total, fd, ft) ->
            runOnUiThread(() -> mProgress.update(cur, done, total, fd, ft)));
        mProgress = new Ui.Progress(this, getString(R.string.exporting, g.title), ops::cancel);
        mProgress.show();
        new Thread(() -> {
            String err = null;
            try {
                LocalEntry src = new LocalEntry(g.dir, g.dir);
                ops.measure(Collections.singletonList(src));
                ops.copy(src, target, g.dir.getName(), FileOps.Conflict.KEEP_BOTH);
            } catch (Exception e) {
                err = e instanceof FileOps.CancelledException ? getString(R.string.cancelled) : e.getMessage();
            }
            final String fErr = err;
            runOnUiThread(() -> {
                mProgress.dismiss();
                if (fErr != null)
                    Ui.error(this, fErr);
                else
                    Toast.makeText(this, R.string.export_done, Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private void openFileManager(File start)
    {
        Intent i = new Intent(this, FileManagerActivity.class);
        if (start != null)
            i.putExtra(FileManagerActivity.EXTRA_START_PATH, start.getAbsolutePath());
        startActivity(i);
    }

    private void launch(GameInfo g)
    {
        if (g.incomplete) {
            Ui.dialog(this).setTitle(g.title).setMessage(R.string.import_incomplete_message)
                .setPositiveButton(R.string.delete, (d, w) -> {
                    LocalEntry.deleteRecursive(g.dir);
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
            return;
        }
        if (g.source == GameInfo.Source.TRADITIONAL && !Storage.hasAccess(this)) {
            mPendingLaunch = g;
            Storage.request(this);
            return;
        }
        if (g.rgssVersion >= 1 && GameDownloader.rtpUrl(g.rgssVersion) != null
            && GameDownloader.rtpDir(this, g.rgssVersion) == null) {
            final GameInfo game = g;
            Ui.dialog(this).setTitle(R.string.rtp_missing)
                .setMessage(getString(R.string.rtp_missing_help, g.title, GameDownloader.rtpName(g.rgssVersion)))
                .setPositiveButton(R.string.download_rtp_short, (d, w) -> downloadRtp(game.rgssVersion))
                .setNeutralButton(R.string.import_rtp_short, (d, w) -> pickZip(REQ_IMPORT_RTP + game.rgssVersion))
                .setNegativeButton(R.string.play_anyway, (d, w) -> startGame(game))
                .show();
            return;
        }
        startGame(g);
    }

    /** Starts the game activity; separated so the runtime package prompt can call it. */
    private void startGame(GameInfo g)
    {
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra(MainActivity.EXTRA_GAME_PATH, g.dir.getAbsolutePath());
        i.putExtra(MainActivity.EXTRA_GAME_TITLE, g.title);
        i.putExtra(MainActivity.EXTRA_GAME_ID, g.id());
        i.putExtra(MainActivity.EXTRA_RGSS, g.rgssVersion);
        i.putExtra(MainActivity.EXTRA_ONESHOT, g.isOneShot);
        if (g.scriptsOverride != null)
            i.putExtra(MainActivity.EXTRA_SCRIPTS, g.scriptsOverride);
        startActivity(i);
    }

    // ------------------------------------------------------------ Settings

    private void showSettings()
    {
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        box.setPadding(p, Ui.dp(this, 8), p, 0);
        scroll.addView(box);

        box.addView(Ui.text(this, getString(R.string.player_name), 14, Ui.COLOR_ACCENT));
        final EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setText(Prefs.get(this).getString("player_name", ""));
        name.setHint(Prefs.deviceName(this));
        box.addView(name);
        box.addView(Ui.text(this, getString(R.string.player_name_help), 12, Ui.COLOR_TEXT_DIM));

        box.addView(space());
        box.addView(Ui.text(this, getString(R.string.wallpaper_setting), 14, Ui.COLOR_ACCENT));
        final RadioGroup wp = new RadioGroup(this);
        String[] modes = {Prefs.WALLPAPER_ASK, Prefs.WALLPAPER_REAL, Prefs.WALLPAPER_VIRTUAL};
        int[] labels = {R.string.wallpaper_ask, R.string.wallpaper_real, R.string.wallpaper_virtual};
        String cur = Prefs.wallpaperMode(this);
        for (int i = 0; i < modes.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(labels[i]);
            rb.setId(1000 + i);
            rb.setTextColor(Ui.COLOR_TEXT);
            wp.addView(rb);
            if (modes[i].equals(cur))
                wp.check(rb.getId());
        }
        box.addView(wp);

        box.addView(space());
        box.addView(Ui.text(this, getString(R.string.gamepad), 14, Ui.COLOR_ACCENT));
        final CheckBox show = new CheckBox(this);
        show.setText(R.string.gamepad_show);
        show.setTextColor(Ui.COLOR_TEXT);
        show.setChecked(Prefs.showGamepad(this));
        box.addView(show);
        final CheckBox diag = new CheckBox(this);
        diag.setText(R.string.gamepad_diagonal);
        diag.setTextColor(Ui.COLOR_TEXT);
        diag.setChecked(Prefs.gamepadDiagonal(this));
        box.addView(diag);
        final CheckBox gpu = new CheckBox(this);
        gpu.setText(R.string.gpu_fix);
        gpu.setTextColor(Ui.COLOR_TEXT);
        gpu.setChecked(Prefs.gpuFix(this));

        final TextView opLabel = Ui.text(this, "", 13, Ui.COLOR_TEXT);
        box.addView(opLabel);
        final SeekBar opacity = new SeekBar(this);
        opacity.setMax(100);
        opacity.setProgress(Prefs.gamepadOpacity(this));
        box.addView(opacity);
        final TextView scLabel = Ui.text(this, "", 13, Ui.COLOR_TEXT);
        box.addView(scLabel);
        final SeekBar scale = new SeekBar(this);
        scale.setMax(150);
        scale.setProgress(Prefs.gamepadScale(this) - 50);
        box.addView(scale);
        SeekBar.OnSeekBarChangeListener l = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean u) {
                opLabel.setText(getString(R.string.gamepad_opacity, opacity.getProgress()));
                scLabel.setText(getString(R.string.gamepad_scale, scale.getProgress() + 50));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        };
        opacity.setOnSeekBarChangeListener(l);
        scale.setOnSeekBarChangeListener(l);
        l.onProgressChanged(null, 0, false);

        box.addView(space());
        box.addView(Ui.text(this, getString(R.string.graphics), 14, Ui.COLOR_ACCENT));
        box.addView(gpu);
        box.addView(Ui.text(this, getString(R.string.gpu_fix_help), 12, Ui.COLOR_TEXT_DIM));

        AlertDialog d = Ui.dialog(this).setTitle(R.string.settings).setView(scroll)
            .setPositiveButton(R.string.save, (di, w) -> {
                Prefs.setPlayerName(this, name.getText().toString());
                int idx = wp.getCheckedRadioButtonId() - 1000;
                if (idx >= 0 && idx < modes.length)
                    Prefs.setWallpaperMode(this, modes[idx]);
                Prefs.setShowGamepad(this, show.isChecked());
                Prefs.setGamepadDiagonal(this, diag.isChecked());
                Prefs.setGamepadOpacity(this, opacity.getProgress());
                Prefs.setGamepadScale(this, scale.getProgress() + 50);
                Prefs.setGpuFix(this, gpu.isChecked());
            })
            .setNegativeButton(android.R.string.cancel, null)
            .create();
        d.show();
    }

    private View space()
    {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, Ui.dp(this, 16)));
        return v;
    }

    private void showAbout()
    {
        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        Ui.dialog(this).setTitle(getString(R.string.app_name) + " " + version)
            .setMessage(getString(R.string.about_text, Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
                abis()))
            .setPositiveButton(android.R.string.ok, null)
            .show();
    }

    @SuppressWarnings("deprecation")
    private static String abis()
    {
        if (Build.VERSION.SDK_INT >= 21)
            return android.text.TextUtils.join(", ", Build.SUPPORTED_ABIS);
        return Build.CPU_ABI + (Build.CPU_ABI2 != null && !Build.CPU_ABI2.isEmpty() ? ", " + Build.CPU_ABI2 : "");
    }
}
