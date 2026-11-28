package com.yenzox.geminicontrol;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Battery-efficient LSPosed module for Gemini app launch and deep-link control.
 * Hooks only menu presentation and ContextImpl.startActivity inside the Google app.
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "GeminiAppControl";
    private static final String TARGET_PACKAGE = "com.google.android.googlequicksearchbox";
    private static final String MENU_TITLE = "Gemini App Control";
    private static final String MENU_VIEW_TAG = "gemini_app_control_menu_item";
    private static final int MENU_ITEM_ID = 0x7F0F0999;

    private static final String PREFS_NAME = "gemini_app_control_prefs";
    private static final String KEY_ALLOWED_PACKAGES = "allowed_packages";

    private static final Pattern CMD_PATTERN = Pattern.compile(
            "CMD:(launch|intent):([a-zA-Z0-9_\\.]+)(?::([^\\s]+))?"
    );

    private static final ThreadLocal<Boolean> IS_DISPATCHING_LOCAL = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }

        hookActivityOptionsMenu();
        hookPopupMenuShow();
        hookViewGroupAddView();
        hookContextImplStartActivity(lpparam.classLoader);
    }

    private void hookActivityOptionsMenu() {
        try {
            XposedHelpers.findAndHookMethod(
                    Activity.class,
                    "onCreateOptionsMenu",
                    Menu.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Menu menu = (Menu) param.args[0];
                            Activity activity = (Activity) param.thisObject;
                            injectMenuItem(menu, activity);
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Failed to hook Activity.onCreateOptionsMenu: " + t.getMessage());
        }
    }

    private void hookPopupMenuShow() {
        try {
            XposedHelpers.findAndHookMethod(
                    PopupMenu.class,
                    "show",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            PopupMenu popup = (PopupMenu) param.thisObject;
                            Context context = resolvePopupContext(popup);
                            if (context != null) {
                                injectMenuItem(popup.getMenu(), context);
                            }
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Failed to hook PopupMenu.show: " + t.getMessage());
        }
    }

    private void hookViewGroupAddView() {
        try {
            XposedHelpers.findAndHookMethod(
                    ViewGroup.class,
                    "addView",
                    View.class,
                    int.class,
                    ViewGroup.LayoutParams.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            ViewGroup parent = (ViewGroup) param.thisObject;
                            View child = (View) param.args[0];
                            if (child == null || MENU_VIEW_TAG.equals(child.getTag())) {
                                return;
                            }
                            if (!isOverflowPopupContainer(parent, child)) {
                                return;
                            }
                            if (parent.findViewWithTag(MENU_VIEW_TAG) != null) {
                                return;
                            }

                            parent.post(() -> {
                                if (parent.findViewWithTag(MENU_VIEW_TAG) == null) {
                                    addComposeFallbackMenuItem(parent);
                                }
                            });
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Failed to hook ViewGroup.addView: " + t.getMessage());
        }
    }

    private void hookContextImplStartActivity(ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.app.ContextImpl",
                    classLoader,
                    "startActivity",
                    Intent.class,
                    Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(IS_DISPATCHING_LOCAL.get())) {
                                return;
                            }

                            Intent intent = (Intent) param.args[0];
                            if (intent == null) {
                                return;
                            }

                            CommandSpec cmd = extractCommand(intent);
                            if (cmd == null) {
                                return;
                            }

                            Context context = (Context) param.thisObject;
                            param.setResult(null);

                            Set<String> allowed = getAllowedPackages(context);
                            if (!allowed.contains(cmd.packageName)) {
                                showToast(context, "Gemini App Control: Blocked " + cmd.packageName);
                                return;
                            }

                            launchLocally(context, cmd);
                        }
                    }
            );
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Failed to hook ContextImpl.startActivity: " + t.getMessage());
        }
    }

    private void injectMenuItem(Menu menu, Context context) {
        if (menu == null || context == null) {
            return;
        }
        for (int i = 0; i < menu.size(); i++) {
            CharSequence title = menu.getItem(i).getTitle();
            if (MENU_TITLE.equals(title)) {
                return;
            }
        }
        MenuItem item = menu.add(Menu.NONE, MENU_ITEM_ID, Menu.NONE, MENU_TITLE);
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        item.setOnMenuItemClickListener(menuItem -> {
            showAppControlDialog(context);
            return true;
        });
    }

    private boolean isOverflowPopupContainer(ViewGroup parent, View child) {
        String parentName = parent.getClass().getName();
        String childName = child.getClass().getName();
        if (parentName.contains("PopupDecorView")
                || parentName.contains("MenuDropDownListView")
                || parentName.contains("PopupViewContainer")
                || childName.contains("PopupViewContainer")) {
            return true;
        }

        ViewGroup.LayoutParams rootParams = parent.getRootView().getLayoutParams();
        if (rootParams instanceof WindowManager.LayoutParams) {
            int type = ((WindowManager.LayoutParams) rootParams).type;
            if (type == WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
                    || type == WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL) {
                return parentName.contains("ComposeView")
                        || parentName.contains("LinearLayout")
                        || parentName.contains("ListView");
            }
        }
        return false;
    }

    private void addComposeFallbackMenuItem(ViewGroup container) {
        Context context = container.getContext();
        TextView itemView = new TextView(context);
        itemView.setTag(MENU_VIEW_TAG);
        itemView.setText(MENU_TITLE);
        itemView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        itemView.setTextColor(isDarkTheme(context) ? Color.WHITE : Color.BLACK);
        itemView.setGravity(Gravity.CENTER_VERTICAL);
        itemView.setClickable(true);
        itemView.setFocusable(true);

        int padH = dpToPx(context, 16);
        int padV = dpToPx(context, 12);
        itemView.setPadding(padH, padV, padH, padV);

        TypedValue outValue = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
            itemView.setBackgroundResource(outValue.resourceId);
        }

        itemView.setOnClickListener(v -> showAppControlDialog(context));

        try {
            container.addView(itemView, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        } catch (Throwable ignored) {
            // Some specialized ViewGroups (e.g., AdapterView) disallow direct addView.
        }
    }

    private void showAppControlDialog(Context rawContext) {
        MAIN_HANDLER.post(() -> {
            Activity activity = resolveActivity(rawContext);
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                showToast(rawContext, "Gemini App Control: Unable to open dialog in current context");
                return;
            }

            PackageManager pm = activity.getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(PackageManager.GET_META_DATA);
            List<AppEntry> userApps = new ArrayList<>();

            for (ApplicationInfo appInfo : installed) {
                if ((appInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
                    CharSequence labelSeq = pm.getApplicationLabel(appInfo);
                    String label = labelSeq != null ? labelSeq.toString() : appInfo.packageName;
                    userApps.add(new AppEntry(label, appInfo.packageName));
                }
            }

            Collections.sort(userApps, Comparator.comparing(a -> a.label.toLowerCase(Locale.ROOT)));

            if (userApps.isEmpty()) {
                showToast(activity, "Gemini App Control: No user-installed apps found");
                return;
            }

            Set<String> allowed = getAllowedPackages(activity);
            String[] displayItems = new String[userApps.size()];
            boolean[] checkedItems = new boolean[userApps.size()];
            for (int i = 0; i < userApps.size(); i++) {
                AppEntry entry = userApps.get(i);
                displayItems[i] = entry.label + "\n" + entry.packageName;
                checkedItems[i] = allowed.contains(entry.packageName);
            }

            new AlertDialog.Builder(activity)
                    .setTitle(MENU_TITLE)
                    .setMultiChoiceItems(displayItems, checkedItems, (dialog, which, isChecked) ->
                            checkedItems[which] = isChecked)
                    .setPositiveButton("Save", (dialog, which) -> {
                        Set<String> updated = new HashSet<>();
                        for (int i = 0; i < userApps.size(); i++) {
                            if (checkedItems[i]) {
                                updated.add(userApps.get(i).packageName);
                            }
                        }
                        saveAllowedPackages(activity, updated);
                        showToast(activity, "Gemini App Control: Saved " + updated.size() + " allowed apps");
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
    }

    private CommandSpec extractCommand(Intent intent) {
        String[] candidates = new String[]{
                intent.getStringExtra(Intent.EXTRA_TEXT),
                intent.getStringExtra(Intent.EXTRA_SUBJECT),
                intent.getDataString()
        };

        for (String candidate : candidates) {
            if (candidate == null || candidate.isEmpty()) {
                continue;
            }
            Matcher matcher = CMD_PATTERN.matcher(candidate);
            if (matcher.find()) {
                String action = matcher.group(1);
                String packageName = matcher.group(2);
                String uri = matcher.group(3);
                if ("launch".equals(action)) {
                    return new CommandSpec(true, packageName, null);
                } else if ("intent".equals(action) && uri != null && !uri.isEmpty()) {
                    return new CommandSpec(false, packageName, uri);
                }
            }
        }
        return null;
    }

    private void launchLocally(Context context, CommandSpec cmd) {
        try {
            Intent targetIntent;
            if (cmd.isLaunch) {
                targetIntent = context.getPackageManager().getLaunchIntentForPackage(cmd.packageName);
                if (targetIntent == null) {
                    showToast(context, "Gemini App Control: No launch intent for " + cmd.packageName);
                    return;
                }
            } else {
                targetIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(cmd.uri));
                targetIntent.setPackage(cmd.packageName);
            }
            targetIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            IS_DISPATCHING_LOCAL.set(Boolean.TRUE);
            try {
                context.startActivity(targetIntent);
            } finally {
                IS_DISPATCHING_LOCAL.set(Boolean.FALSE);
            }
        } catch (Throwable t) {
            showToast(context, "Gemini App Control: Failed to launch " + cmd.packageName);
        }
    }

    private Set<String> getAllowedPackages(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> stored = prefs.getStringSet(KEY_ALLOWED_PACKAGES, Collections.emptySet());
        return stored != null ? new HashSet<>(stored) : new HashSet<>();
    }

    private void saveAllowedPackages(Context context, Set<String> packages) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putStringSet(KEY_ALLOWED_PACKAGES, new HashSet<>(packages)).apply();
    }

    private Context resolvePopupContext(PopupMenu popup) {
        try {
            Object ctx = XposedHelpers.getObjectField(popup, "mContext");
            if (ctx instanceof Context) {
                return (Context) ctx;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object anchor = XposedHelpers.getObjectField(popup, "mAnchor");
            if (anchor instanceof View) {
                return ((View) anchor).getContext();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Activity resolveActivity(Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }

    private boolean isDarkTheme(Context context) {
        int nightMode = context.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return nightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    private int dpToPx(Context context, int dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                dp,
                context.getResources().getDisplayMetrics()
        ));
    }

    private void showToast(Context context, String message) {
        MAIN_HANDLER.post(() -> Toast.makeText(context.getApplicationContext(), message, Toast.LENGTH_SHORT).show());
    }

    private static final class AppEntry {
        final String label;
        final String packageName;

        AppEntry(String label, String packageName) {
            this.label = label;
            this.packageName = packageName;
        }
    }

    private static final class CommandSpec {
        final boolean isLaunch;
        final String packageName;
        final String uri;

        CommandSpec(boolean isLaunch, String packageName, String uri) {
            this.isLaunch = isLaunch;
            this.packageName = packageName;
            this.uri = uri;
        }
    }
}
