package dev.kuangjia.container.hook;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import dev.kuangjia.container.store.ApkSetKt;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.*;
import java.util.ArrayList;
import java.util.List;

public final class ModuleFramework implements XposedInterface {
    private final ApplicationInfo module;
    private final List<HookHandle> handles = new ArrayList<>();
    public ModuleFramework(ApplicationInfo module) { this.module = module; }
    public String getFrameworkName() { return "Kuangjia experimental"; }
    public String getFrameworkVersion() { return dev.kuangjia.container.BuildConfig.VERSION_NAME; }
    public long getFrameworkVersionCode() { return dev.kuangjia.container.BuildConfig.VERSION_CODE; }
    public long getFrameworkProperties() { return 0; }
    public HookBuilder hook(Executable target) {
        HookBuilder delegate = HookEngine.builder(target, this);
        return new HookBuilder() {
            public HookBuilder setId(String value) { delegate.setId(value); return this; }
            public HookBuilder setPriority(int value) { delegate.setPriority(value); return this; }
            public HookBuilder setExceptionMode(ExceptionMode value) { delegate.setExceptionMode(value); return this; }
            public HookHandle intercept(Hooker hooker) {
                HookHandle handle = delegate.intercept(hooker);
                handle = track(handle);
                try {
                    dev.kuangjia.container.runtime.RuntimeLog.INSTANCE.line(
                        "MODULE_HOOK_REGISTERED package=" + module.packageName + " method=" + target);
                } catch (Throwable ignored) { /* Observability must not alter hook registration. */ }
                return handle;
            }
        };
    }
    private HookHandle track(HookHandle handle) {
        synchronized (handles) { handles.add(handle); }
        return new HookHandle() {
            public Executable getExecutable() { return handle.getExecutable(); }
            public String getId() { return handle.getId(); }
            public void unhook() { handle.unhook(); synchronized (handles) { handles.remove(handle); } }
            public HookHandle replaceHook(Hooker hooker) {
                synchronized (handles) {
                    HookHandle replacement = handle.replaceHook(hooker);
                    handles.remove(handle);
                    return track(replacement);
                }
            }
        };
    }
    public void rollback() { synchronized (handles) { handles.forEach(HookHandle::unhook); handles.clear(); } }
    public boolean deoptimize(Executable target) { return NativeBridge.deoptimize(target); }
    public HookBuilder hookClassInitializer(Class<?> type) { throw unsupported("class initializer hook"); }
    public Invoker<?, Method> getInvoker(Method method) { throw unsupported("method invoker"); }
    public <T> CtorInvoker<T> getInvoker(Constructor<T> ctor) { throw unsupported("constructor invoker"); }
    public void log(int priority, String tag, String message) { Log.println(priority, tag, message); }
    public void log(int priority, String tag, String message, Throwable t) {
        log(priority, tag, message + (t == null ? "" : "\n" + Log.getStackTraceString(t)));
    }
    public ApplicationInfo getModuleApplicationInfo() { return ApkSetKt.snapshot(module); }
    public SharedPreferences getRemotePreferences(String group) { throw unsupported("remote preferences"); }
    public String[] listRemoteFiles() { throw unsupported("remote files"); }
    public ParcelFileDescriptor openRemoteFile(String name) { throw unsupported("remote files"); }
    private UnsupportedOperationException unsupported(String feature) {
        return new UnsupportedOperationException(feature + " is not implemented by Kuangjia modern API subset");
    }
}
