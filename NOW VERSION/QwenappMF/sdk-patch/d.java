package com.xiaomi.xms.wearable;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.ServiceConnection;
import android.util.ArrayMap;

import com.xiaomi.xms.wearable.auth.Permission;
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener;
import com.xiaomi.xms.wearable.node.IDataListener;
import com.xiaomi.xms.wearable.node.OnDataChangedListener;
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * Замена обфусцированного класса d из xms-wearable-lib: соединение с мостом.
 * Отличие от оригинала — пакет сервиса выбирается из настроек приложения
 * ("bridge_app": mf | notify), поэтому один APK работает и с Mi Fitness,
 * и с Notify For Xiaomi. Поля и подписи членов совпадают с оригиналом:
 * внутренние классы d$a/d$b/d$c и остальные классы SDK читают их напрямую.
 */
public class d {

    public static final String a = "com.xiaomi.xms.wearable.d";

    public static d b;

    // диагностика для журнала приложения: что выбралось и чем кончилось
    public static String chosenPkg = "?";
    public static boolean bindOk;

    public final Context c;

    public boolean d;

    public final LinkedList<d$d> e;

    public volatile b f;

    public final b g;

    public final List<OnServiceConnectionListener> h;

    public final ServiceConnection i;

    public IDataListener.Stub j;

    public ArrayMap<Integer, OnDataChangedListener> k;

    public volatile OnMessageReceivedListener l;

    public static d a(Context ctx) {
        synchronized (d.class) {
            if (b == null) {
                b = new d(ctx);
            }
            return b;
        }
    }

    public d(Context ctx) {
        e = new LinkedList<>();
        h = new ArrayList<>();
        try {
            // d$a/d$b/d$c помечены вложенными классами d — javac искажает
            // прямые вызовы их конструкторов, поэтому создаём рефлексией
            // ровно оригинальным конструктором (d)
            i = (ServiceConnection) Class.forName("com.xiaomi.xms.wearable.d$a")
                    .getDeclaredConstructor(d.class).newInstance(this);
            j = (IDataListener.Stub) Class.forName("com.xiaomi.xms.wearable.d$b")
                    .getDeclaredConstructor(d.class).newInstance(this);
            java.lang.reflect.InvocationHandler handler =
                    (java.lang.reflect.InvocationHandler) Class.forName(
                            "com.xiaomi.xms.wearable.d$c")
                            .getDeclaredConstructor(d.class).newInstance(this);
            k = new ArrayMap<>();
            c = ctx.getApplicationContext();
            a();
            g = (b) Proxy.newProxyInstance(b.class.getClassLoader(),
                    new Class[]{b.class}, handler);
        } catch (Throwable t) {
            throw new IllegalStateException("SDK: внутренние классы не создались", t);
        }
    }

    public static boolean a(d inst, boolean v) {
        return inst.d = v;
    }

    public void a() {
        if (f == null && !d) {
            // action сервиса моста — литералом, как в оригинале (константа a
            // в оригинале была лог-тегом класса, а не action)
            Intent intent = new Intent("com.xiaomi.wearable.XMS_WEARABLE_SERVICE");
            // какой мост предпочитает пользователь: "mf" (по умолчанию)
            // или "notify"; привязывается первый найденный, остальные — запасные
            String pref = "mf";
            try {
                pref = c.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                        .getString("bridge_app", "mf");
            } catch (Throwable ignored) {
            }
            ArrayList<String> order = new ArrayList<>();
            if ("notify".equals(pref)) {
                order.add("com.mc.xiaomi1");
                order.add("com.mc.xiaomi1.huawei");
                order.add("com.mi.health");
                order.add("com.xiaomi.wearable");
            } else {
                order.add("com.mi.health");
                order.add("com.xiaomi.wearable");
                order.add("com.mc.xiaomi1");
                order.add("com.mc.xiaomi1.huawei");
            }
            PackageManager pm = c.getPackageManager();
            String chosen = order.get(0);
            for (String p : order) {
                intent.setPackage(p);
                if (pm.resolveService(intent, 0) != null) {
                    chosen = p;
                    break;
                }
            }
            intent.setPackage(chosen);
            // результат bindService обязателен: пока он true, прокси SDK
            // ставит вызовы в очередь и дожидается соединения, а не роняет их
            d = c.bindService(intent, i, 1);
            chosenPkg = chosen;
            bindOk = d;
        }
    }
}
