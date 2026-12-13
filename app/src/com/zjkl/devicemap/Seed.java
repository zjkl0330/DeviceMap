package com.zjkl.devicemap;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 首次启动时把 assets 里预置的账号导入本地存储。
 *
 * 这样装完直接就能用，不用再手动粘贴 Cookie。
 * 只在第一次执行（用 seeded 标记），之后用户自己切换/删除都不会被覆盖。
 */
public class Seed {

    private static final String FLAG = "seeded_v1";

    public static void run(Context ctx, Store store) {
        SharedPreferences sp = ctx.getSharedPreferences("devicemap", Context.MODE_PRIVATE);
        if (sp.getBoolean(FLAG, false)) return;
        sp.edit().putBoolean(FLAG, true).apply();

        try {
            InputStream is = ctx.getAssets().open("seed_account.json");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();

            JSONObject env = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            JSONArray accs = env.optJSONArray("accounts");
            if (accs == null) return;

            for (int i = 0; i < accs.length(); i++) {
                JSONObject a = accs.optJSONObject(i);
                if (a == null) continue;
                JSONArray cs = a.optJSONArray("cookies");
                if (cs == null || cs.length() == 0) continue;
                try {
                    store.upsertAccount(cs, a.optString("name"));
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }

        seedOppo(ctx, store);
    }

    /** 预置 OPPO 登录态。 */
    private static void seedOppo(Context ctx, Store store) {
        // 只要本地还没有 OPPO 凭证就导入；已有则不动（用户可能换过账号）
        if (store.hasOppo()) return;
        try {
            InputStream is = ctx.getAssets().open("seed_oppo.json");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
            JSONObject o = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            String cookies = o.optString("cookies");
            String tk = o.optString("tokenkey");
            if (cookies.length() > 0) store.saveOppo(cookies, tk);
        } catch (Exception ignored) {
        }
    }
}
