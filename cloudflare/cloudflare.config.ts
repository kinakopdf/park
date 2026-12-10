// パーク伝言板（Durable Objects 版）を、Cloudflare 公式の cf コマンドで
// デプロイするための最小設定ひな形です。
//
// 使い方:
//   1. 下の "park-relay"（2か所）を、自分の Worker 名に書き換える
//   2. このフォルダ（cloudflare/）で `cf deploy` を実行する
//
// ダッシュボード上で Worker とバインディングを作る方法でも構いません。
// そちらの手順は BUILD_WITH_MUSE.md を見てください。
import { bindings, defineConfig, exports } from "cf/config";

export default defineConfig({
	worker: {
		name: "park-relay",
		compatibilityDate: "2026-12-01",
		entrypoint: "worker.js",
		env: {
			PARK_ROOM: bindings.durableObject({
				worker: "park-relay",
				exportName: "ParkRoom",
			}),
		},
		exports: {
			ParkRoom: exports.durableObject({
				storage: "sqlite",
			}),
		},
	},
});
