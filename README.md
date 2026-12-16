# ファイルマネージャー+

Android用 超軽量・超高速ローカルファイルマネージャー。ネイティブKotlin + バニラView/RecyclerView構成（余計なframework依存ゼロ）。

## 機能

- **ホームグリッド**（3列）: メインストレージ / ダウンロード / ストレージ分析 / 画像 / オーディオ / 動画 / ドキュメント / アプリ / 新着ファイル / ごみ箱
  - 各タイルに容量・件数を非同期表示（MediaStore集計クエリ + StorageStatsManagerで instant）
- **ファイルブラウザ**: フォルダ移動、並び替え（名前/サイズ/更新日・昇降）、隠しファイル表示、新規フォルダ、名前変更、コピー/移動（先フォルダ選択ピッカー）、ZIP圧縮/展開、共有、詳細、お気に入り、検索（現在フォルダ + 再帰検索）、マルチ選択（ long press → CAB）
- **メディアビューア**: 画像/動画グリッド（サムネイル非同期ロード+キャッシュ）、オーディオ/ドキュメント/新着リスト、200件ページング
- **アプリ管理**: インストール済みアプリ一覧・容量（appBytes+dataBytes）、開く/APK共有/アンインストール
- **ストレージ分析**: 全体使用率 + カテゴリ別（画像/音/動/ドキュメント/アプリ/その他）バーチャート
- **ごみ箱**: 削除は `.fm_trash` へ移動（復元メタデータ付き）、復元・完全削除・空にする
- **クラウド / リモート / ネットワーク**（v1.1）:
  - クラウド: WebDAV接続の保存・閲覧・DL/UP・mkdir・削除
  - リモート: FTP接続の保存・閲覧・DL/UP・mkdir・削除
  - ネットワーク: mDNSでLANのFTP/WebDAV/SMBデバイスを探索→接続、手動接続も可
- **テーマ**: システム/ライト/ダーク（DayNight）、削除確認ON/OFF

## ビルド

```bash
# 要件: JDK 17, Android SDK (platform 35, build-tools 34.0.0), Rust (v1.1以降)
# 1) ネイティブコアのビルド（3ABI）
cd rust
for t in aarch64-linux-android armv7-linux-androideabi x86_64-linux-android; do
  cargo build --release --target $t
done
cp $CARGO_TARGET_DIR/$t/release/libfmcore.so ../app/src/main/jniLibs/<abi>/
# 2) APK
cd .. && ./gradlew assembleRelease
# → app-arm64-v8a-release.apk (約1.8MB) / armeabi-v7a / x86_64 / universal (約3.7MB)
```

Android Studioで開いてもそのままビルド可能。

### 署名
ローカルの `keystore.properties`（Git管理外）または環境変数（`FM_KEYSTORE_FILE`, `FM_KEYSTORE_PASSWORD`, `FM_KEY_ALIAS`, `FM_KEY_PASSWORD`）でリリース署名を設定します。
再作成する場合:
```bash
keytool -genkeypair -keystore app/keystore/fm.jks -alias fm -keyalg RSA -keysize 2048 -validity 10000 -storepass <your-password> -keypass <your-password> -dname "CN=FileManager Plus"
```

## 権限

- Android 11+: `MANAGE_EXTERNAL_STORAGE`（すべてのファイルへのアクセス）を初回起動時に案内。拒否時は制限モードで動作。
- Android 10以下: READ/WRITE_EXTERNAL_STORAGE
- `QUERY_ALL_PACKAGES`: アプリ一覧表示用

## 技術方針（超高速・超軽量の理由）

- **v1.1から処理中核をRust製ネイティブコア（`libfmcore.so`）へ**: ディレクトリ走査/コピー/移動/削除/ZIP/ごみ箱/再帰検索/FTP/WebDAV/mDNS探索をすべてRustで実装（JNI経由）。Kotlin側はUIのみ
- Rust依存は最小構成: jni + zip(deflate) + suppaftp(FTP) + ureq(WebDAV/HTTP) + mdns-sd のみ。TLS・SMBライブラリは不含（重量回避）
- `opt-level="s"` + LTO + strip → arm64 .so 約2.2MB
- データベース不使用: 一覧はMediaStore集計/ディレクトリ listings の LRUMemキャッシュ、ごみ箱はJSONメタファイル
- 全IOはコルーチン(Dispatchers.IO)、UIはDiffUtil/ListAdapter
- R8 minify + shrinkResources + ABI分割 → 実機用APK 約1.8MB

## 構成

```
app/src/main/java/com/shinsuke/filemanager/
  App.kt / Prefs.kt          起動・設定
  MainActivity.kt            ホームグリッド+ドロワー+権限
  FileBrowserActivity.kt     ファイル操作本体（ブラウザ/ピッカー/ごみ箱/お気に入り）
  MediaBrowserActivity.kt    メディア/ドキュメント/新着
  AppsActivity.kt            アプリ一覧
  StorageActivity.kt         ストレージ分析
  SettingsActivity.kt        設定
  FileOps.kt / Media.kt      コアロジック（RustコアへのJNI橋渡し、MediaStoreクエリ）
  FmCore.kt                  JNIバインディング（Rustコア）
  RemoteActivity.kt          クラウド/リモート接続一覧
  RemoteBrowserActivity.kt   FTP/WebDAVブラウザ
  NetworkActivity.kt         LAN探索・手動接続
  Conns.kt                   接続情報の保存
  Node.kt / DirCache.kt / Util.kt
rust/
  src/lib.rs                 JNIエントリポイント
  src/local.rs               ローカルFS操作（走査/コピー/zip/ごみ箱/検索）
  src/remote.rs              FTP/WebDAVクライアント
  src/net.rs                 mDNS探索
```

## Phase 2 予定

クラウド（Google Drive等）/ リモート（FTP/SFTP/WebDAV）/ ネットワーク（SMB近隣検索）のタイルは未実装（重い依存が必要ため）。