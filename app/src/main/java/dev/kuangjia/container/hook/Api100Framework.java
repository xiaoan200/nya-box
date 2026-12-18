package dev.kuangjia.container.hook;

import android.content.pm.ApplicationInfo;
import dev.kuangjia.container.store.ApkSetKt;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;
import io.github.libxposed.api.XposedInterface;

/** Reflective boundary: no API100 type is resolved in the host/API102 class loader. */
public final class Api100Framework {
    private final ClassLoader api;
    private final ApplicationInfo module;
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    public Api100Framework(ClassLoader api, ApplicationInfo module) { this.api=api;this.module=module; }
    private Class<?> type(String name) throws ClassNotFoundException {return api.loadClass("io.github.libxposed.api."+name);}
    private Object proxy(Class<?> iface, InvocationHandler body) {
        return Proxy.newProxyInstance(api,new Class<?>[]{iface},(p,m,a)->{
            if(m.getDeclaringClass()==Object.class) {
                switch(m.getName()) {
                    case "toString":return "Kuangjia API100 "+iface.getName();
                    case "hashCode":return System.identityHashCode(p);
                    case "equals":return p==a[0];
                }
            }
            return body.invoke(p,m,a==null?new Object[0]:a);
        });
    }
    public void load(Class<?> entry,String target,String processName,ApplicationInfo targetInfo,ClassLoader targetLoader) throws Throwable {
        Class<?> iface=type("XposedInterface");
        Object framework=proxy(iface,(p,m,a)->call(m,a));
        Class<?> loaded=type("XposedModuleInterface$ModuleLoadedParam");
        Object loadParam=proxy(loaded,(p,m,a)->{
            switch(m.getName()){case "isSystemServer":return false;case "getProcessName":return processName;default:throw unsupported(m.getName());}
        });
        Object instance;
        try {instance=entry.getConstructor(iface,loaded).newInstance(framework,loadParam);}
        catch(NoSuchMethodException failure){throw dev.kuangjia.container.runtime.ModuleInitialization.failure(module.packageName,entry.getName(),"API100.constructor",new UnsupportedOperationException("API100 requires annotation-based 2024 ABI; early XposedContext ABI unsupported",failure));}
        catch(Throwable failure){throw dev.kuangjia.container.runtime.ModuleInitialization.failure(module.packageName,entry.getName(),"API100.constructor",failure);}
        Class<?> pkg=type("XposedModuleInterface$PackageLoadedParam");
        Object param=proxy(pkg,(p,m,a)->{
            switch(m.getName()) {
                case "getPackageName":return target;
                case "getApplicationInfo":return ApkSetKt.snapshot(targetInfo);
                case "getDefaultClassLoader":case "getClassLoader":return targetLoader;
                case "isFirstPackage":return true;
                default:throw unsupported(m.getName());
            }
        });
        try {entry.getMethod("onPackageLoaded",pkg).invoke(instance,param);}
        catch(Throwable failure){throw dev.kuangjia.container.runtime.ModuleInitialization.failure(module.packageName,entry.getName(),"onPackageLoaded",failure);}
    }
    private Object call(Method method,Object[] a) throws Throwable {
        switch(method.getName()) {
            case "getFrameworkName":return "Kuangjia experimental";
            case "getFrameworkVersion":return dev.kuangjia.container.BuildConfig.VERSION_NAME;
            case "getFrameworkVersionCode":return (long)dev.kuangjia.container.BuildConfig.VERSION_CODE;
            case "getFrameworkPrivilege":return 2;
            case "getApplicationInfo":return ApkSetKt.snapshot(module);
            case "deoptimize":return NativeBridge.deoptimize((Executable)a[0]);
            case "invokeOrigin":return HookEngine.invokeOriginal((Method)a[0],a[1],(Object[])a[2]);
            case "log":android.util.Log.i("KuangjiaAPI100",String.valueOf(a[0]),a.length>1?(Throwable)a[1]:null);return null;
            case "hook":return register((Executable)a[0],a.length==3?(Integer)a[1]:50,(Class<?>)a[a.length-1],method.getReturnType());
            default:throw unsupported(method.getName());
        }
    }
    private static UnsupportedOperationException unsupported(String feature){return new UnsupportedOperationException("API100 capability not implemented: "+feature);}
    private static boolean annotated(AnnotatedElement e,String simple) {
        for(Annotation a:e.getDeclaredAnnotations())if(a.annotationType().getName().equals("io.github.libxposed.api.annotations."+simple))return true;
        return false;
    }
    private Object register(Executable executable,int priority,Class<?> hooker,Class<?> handleType) throws Exception {
        if(!type("XposedInterface$Hooker").isAssignableFrom(hooker) || !annotated(hooker,"XposedHooker"))throw new IllegalArgumentException("Invalid API100 hooker");
        Method before=null,after=null;
        for(Method m:hooker.getDeclaredMethods()) {
            if(annotated(m,"BeforeInvocation")){if(before!=null)throw new IllegalArgumentException("Duplicate before callback");before=m;}
            if(annotated(m,"AfterInvocation")){if(after!=null)throw new IllegalArgumentException("Duplicate after callback");after=m;}
        }
        Class<?> beforeType=type("XposedInterface$BeforeHookCallback"),afterType=type("XposedInterface$AfterHookCallback");
        if(before==null && after==null)throw new IllegalArgumentException("Missing API100 callbacks");
        if(before!=null && (!Modifier.isStatic(before.getModifiers()) || !Modifier.isPublic(before.getModifiers()) || before.getParameterCount()!=1 || before.getParameterTypes()[0]!=beforeType))throw new IllegalArgumentException("Invalid before signature");
        if(after!=null && (!Modifier.isStatic(after.getModifiers()) || !Modifier.isPublic(after.getModifiers()) || after.getReturnType()!=void.class || after.getParameterCount()<1 || after.getParameterCount()>2 || after.getParameterTypes()[0]!=afterType))throw new IllegalArgumentException("Invalid after signature");
        if(after!=null && after.getParameterCount()==2 && (before==null || before.getReturnType()==void.class || after.getParameterTypes()[1]!=before.getReturnType()))throw new IllegalArgumentException("Callback context type mismatch");
        if(before!=null)before.setAccessible(true);
        if(after!=null)after.setAccessible(true);
        final Method pre=before,post=after;
        XposedInterface.HookHandle handle=HookEngine.builder(executable,this).setPriority(priority).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(chain->{
            State state=new State(executable,chain.getThisObject(),chain.getArgs().toArray());
            Object context=null;
            try {if(pre!=null)context=pre.invoke(null,proxy(beforeType,state));}
            catch(Throwable error){android.util.Log.e("KuangjiaAPI100","Before callback failed",unwrap(error));state.result=null;state.error=null;state.skipped=false;}
            if(!state.skipped)try{state.result=chain.proceed(state.args);}catch(Throwable error){state.error=error;}
            Object result=state.result;Throwable error=state.error;
            try {if(post!=null){Object callback=proxy(afterType,state);if(post.getParameterCount()==1)post.invoke(null,callback);else post.invoke(null,callback,context);}}
            catch(Throwable failure){android.util.Log.e("KuangjiaAPI100","After callback failed",unwrap(failure));state.result=result;state.error=error;}
            if(state.error!=null)throw state.error;return state.result;
        });
        synchronized(handles){handles.add(handle);}
        try {dev.kuangjia.container.runtime.RuntimeLog.INSTANCE.line("MODULE_HOOK_REGISTERED package="+module.packageName+" api=100 method="+executable);}catch(Throwable ignored){}
        return proxy(handleType,(p,m,a)->{switch(m.getName()){case "getOrigin":return executable;case "unhook":handle.unhook();synchronized(handles){handles.remove(handle);}return null;default:throw unsupported(m.getName());}});
    }
    private static Throwable unwrap(Throwable t){return t instanceof InvocationTargetException?((InvocationTargetException)t).getCause():t;}
    public void rollback(){synchronized(handles){for(XposedInterface.HookHandle h:handles)h.unhook();handles.clear();}}
    private static final class State implements InvocationHandler {
        final Executable method;final Object receiver;final Object[] args;Object result;Throwable error;boolean skipped;
        State(Executable m,Object r,Object[] a){method=m;receiver=r;args=a;}
        public Object invoke(Object proxy,Method m,Object[] a){
            switch(m.getName()) {
                case "getMember":return method;case "getThisObject":return receiver;case "getArgs":return args;
                case "getResult":return result;case "getThrowable":return error;case "isSkipped":return skipped;
                case "returnAndSkip":skipped=true;result=a[0];error=null;return null;
                case "throwAndSkip":skipped=true;error=(Throwable)a[0];result=null;return null;
                case "setResult":result=a[0];error=null;return null;case "setThrowable":error=(Throwable)a[0];result=null;return null;
                default:throw unsupported(m.getName());
            }
        }
    }
}
