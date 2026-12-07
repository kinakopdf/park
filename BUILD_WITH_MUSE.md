# ハウス v2.4（ブリッジ版）ビルド＆セットアップ手順書（Muse 向け）

この文書は、ユーザーの Muse が読んで、そのまま実行するための手順書です。
ユーザーが「このキットで『ハウス v2.4』をビルドしてセットアップして」と頼んだら、以下を順に実行してください。
この文書だけで完結するよう書かれています。分からない点は推測で進めず、ユーザーに確認してください。

## これは何か

- 「ハウス」は、muse.ai 専用の小さな Android ブラウザアプリです。
  タブが3つあり、タブごとに別の Muse アカウントで同時ログインできます
  （タブごとに別プロセス＋ WebView のデータ領域を分離しているため混ざりません）。
- v2.4 は、これに「自動操作ブリッジ」を組み合わせた版です。
  Muse が、ユーザーのスマホの中のタブ内ブラウザを外から操作できます
  （ページを開く・読む・押す・入力する等）。結果は道具の結果として返るので、
  チャット本文に読み取った内容がベタ貼りされることはありません。
- 中継には、ユーザー自身の Google アカウントで作る **Google Apps Script（GAS）** を
  「伝言板」として使います。サーバー契約・サーバー代は不要で、URL は固定です。
- 通信の中身はすべて **ChaCha20 + HMAC-SHA256 でエンドツーエンド暗号化** されます。
  伝言板の管理人である Google にも中身は読めません。伝言板のメモは5分で自動消滅します。
- Meta 公式アプリではありません。個人制作の非公式ツールです。

## 中身

- `app/` … アプリのソースコード一式（Java、Gradle 不使用、ビルドスクリプト付き）
- `bridge/` … Muse 側の操作道具（`house_browser.py`）と、Muse へ渡す説明文（`MUSE_INSTRUCTIONS.md`）
- `gas/` … 伝言板のコード（`Code.gs`。`Code.txt` は同じ内容のテキスト版で、スマホでコピーしやすい形です）

## 前提

- Linux 環境（あなたの作業用コンピュータ）で、インターネット接続と数GBの空き容量があること。
- ユーザーの Android 端末は Android 8.0 以降（minSdk 26 / targetSdk 34）。
- ユーザーが Google アカウントを持っていること（伝言板の作成に使います）。

## 手順

### 1. JDK 17 を用意する

- Temurin JDK 17 を https://adoptium.net/ から取得し、`~/workspace/tools/jdk/` 以下に展開してください。
  （apt での導入が不安定な環境では、公式 tar.gz の展開が確実です）

### 2. Android SDK の最小セットを用意する

- `~/workspace/tools/android-sdk/` に、次を配置してください。
  - `platforms/android-34/`（Android SDK Platform 34）
  - `build-tools/34.0.0/`（Android SDK Build-Tools 34.0.0）
- 取得元は Google 公式 https://dl.google.com/android/repository/ です。
  sdkmanager が使える環境では `sdkmanager "platforms;android-34" "build-tools;34.0.0"` で構いません。
  使えない環境では、リポジトリの XML が指す zip を直接ダウンロードして展開してください。

### 3. ビルドする

```bash
cd app
chmod +x build.sh
./build.sh
```

- 署名鍵（`personal.keystore`）は初回ビルド時にその場で自動生成されます。
  **この鍵はビルドした人のもの**です。他人の鍵で署名した APK は配らないでください。
  更新版を出すときは同じ鍵が必要なので、鍵ファイル（`app/personal.keystore` と
  `app/.keystore.pass`）はユーザーの環境に大切に保管してください。鍵を失うと更新を出せなくなります。
- 成功すると `app/out/house.apk` ができます。ビルド末尾の `aapt2 dump badging` 出力で
  `package: name='jp.kinako.house' versionCode='6' versionName='2.4'` と出れば正常です。

### 4. ユーザーに渡してインストールしてもらう

- APK をユーザーがスマホで開ける形（ダウンロードリンク等）で渡し、
  「提供元不明アプリのインストール許可が必要な場合がある」ことを伝えてください。
- インストール後、ユーザーが各タブで自分の Muse アカウントにログインすれば、
  まず普通のハウスとして使えます。ログイン情報は端末内のアプリ専用領域にのみ保存されます。

### 5. 伝言板（Google Apps Script）を用意する（ユーザー作業・初回のみ約2分）

ユーザーに、同梱の `gas/Code.gs`（スマホでは `gas/Code.txt`）の内容を使って、
自分の Google アカウントで次を行ってもらってください。

1. https://script.google.com/ を開き「新しいプロジェクト」を作成
2. デフォルトのコードを消して、`Code.gs` の内容をすべて貼り付けて保存
3. 右上の「デプロイ」→「新しいデプロイ」→ 種類の選択で「ウェブアプリ」を選択
   - 次のユーザーとして実行：**自分**
   - アクセスできるユーザー：**全員**
4. 「デプロイ」を押し、表示されたウェブアプリ URL
   （`https://script.google.com/macros/s/.../exec`）をコピーして Muse に伝える

### 6. 合言葉を発行し、スマホ側を設定する

```bash
# ユーザーから受け取った GAS URL を登録し、合言葉を発行する
python3 bridge/house_browser.py init --gas-url "https://script.google.com/macros/s/.../exec"
```

- 設定は `bridge/.house_config.json` に保存されます。このファイルには合言葉が入るので、
  公開したり他人に渡したりしないでください。
- 出力された合言葉（`house-...`）をユーザーに伝え、スマホの「ハウス」で、
  使いたいタブを開いて次を設定してもらってください。
  - 「自動操作ブリッジ設定」を開く
  - 「自動操作ブリッジを有効化」を ON
  - 「合言葉 / トークン」に合言葉、「中継 URL」に GAS の URL を貼り付けて **保存**
  - 状態が「待機中（Apps Script 接続OK）」になれば成功です
  - あわせて、そのタブのメニューから「バッテリー最適化を除外（Doze対策）」も設定してもらってください

### 7. 疎通確認

```bash
python3 bridge/house_browser.py status
python3 bridge/house_browser.py --tab 1 ping
python3 bridge/house_browser.py --tab 1 open "https://example.com"
python3 bridge/house_browser.py --tab 1 read
```

- `status` で対象タブが `online: true`、`ping` で `{"ok": true, ...}`、
  `open`→`read` でページ本文が返れば開通完了です。

## 日常の使い方（Muse が実行）

```bash
python3 bridge/house_browser.py status                      # 全タブの接続状態
python3 bridge/house_browser.py --tab 1 ping                # 往復確認（今のページ情報が返る）
python3 bridge/house_browser.py --tab 1 open "https://example.com"
python3 bridge/house_browser.py --tab 1 read                # 本文＋操作できる要素の一覧（番号付き）
python3 bridge/house_browser.py --tab 1 click 5             # read の番号で押す
python3 bridge/house_browser.py --tab 1 type 2 "検索キーワード"
python3 bridge/house_browser.py --tab 1 scroll 600
python3 bridge/house_browser.py --tab 1 back
```

- 1つの操作には10〜20秒ほどかかります。気長に待ってください。
- スマホを閉じている（画面オフ・アプリが裏側）状態でも、常駐サービスが生きていれば届きます。
  ただしアプリを「強制停止」した場合と、スマホの電源が切れている場合は届きません。
- スクリーンショットは、この方式では画像として Muse に渡せません（未対応です）。

## タブごとに担当を分ける

- ブリッジの設定（URL と合言葉）はタブごとに独立しています。
- 伝言板（GAS URL）は3タブ共通で構いません。**合言葉だけタブごとに別**にすれば、
  伝言板の中の置き場所も暗号の鍵もタブごとに分かれます。
- 合言葉は、そのタブを担当する Muse が自分の環境で `init` して発行し、
  ユーザーが該当タブの設定に貼る形が原則です。発行した Muse 以外は、
  そのタブを見たり操作したりできません。
- もっと分けたい場合は、伝言板自体をタブごとに別々に作る（Google アカウントを分ける）こともできます。

## v2.4 の特徴（常駐サービスの種類）

- 常駐サービス（画面オフでも伝言板を見に行く仕組み）の種類を、
  v2.3 の `dataSync` から **`specialUse`** に変更しました。
- `dataSync` には Android の決まりで連続実行の上限（目安として24時間のうち合計約6時間）があり、
  上限に達すると OS に常駐を止められます。`specialUse` は、その上限の対象外です。
- **正直な注意**：上限が本当に当たらなくなったかどうかは、長時間（6時間超）置く実証がまだ済んでいません。
  短時間の動作（常駐が入ること、ブリッジの往復）は確認済みです。
- 将来の Android で種類ごとの扱いが変わる可能性はあります。

## 常駐と電池の注意

- 常駐を ON にすると、画面オフでもアプリが裏で動き続けます。電池の減りは少し早くなります。
- バッテリー最適化の除外を設定すると、Android の節電（Doze）で眠らされにくくなり安定します。
  アプリ内には除外を OFF に戻す設定はありません（Android の決まり）。戻す場合は
  Android の設定アプリから「設定 → アプリ → ハウス → バッテリー」で「最適化」を選び直してください。
- 3タブすべてを常駐させると、電池・常駐の持ち・伝言板の無料枠の消費はだいたい3倍のペースになります。
  普段は使うタブだけ ON にするのがおすすめです。
- Google Apps Script の無料枠には1日の上限があります。回数の正確な目安は未測定です。

## 安全ルール（必ず守ること）

- 「購入」「注文確定」「決済」「支払」「送信」「削除」「退会」「解約」などの危険操作は
  スマホ側のガードで停止し `needsConfirmation: true` が返ります。
  必ずチャットでユーザーの承認を得てから `--confirm` を付けて再実行してください。
- パスワードは、チャットで受け取ったり、代わりに
...[truncated 2054 chars]