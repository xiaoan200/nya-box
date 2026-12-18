package android.content.res;
public class XModuleResources extends Resources {
    private XModuleResources(AssetManager a,Resources r){super(a,r.getDisplayMetrics(),r.getConfiguration());}
    public static XModuleResources createInstance(String path,XResources original){
        try {
            AssetManager a=AssetManager.class.getDeclaredConstructor().newInstance();
            java.lang.reflect.Method add=AssetManager.class.getDeclaredMethod("addAssetPath",String.class);
            if ((Integer)add.invoke(a,path)==0) throw new IllegalArgumentException("Cannot load module resources: "+path);
            for (String part : dev.kuangjia.container.runtime.GuestRuntime.moduleResourceSplits(path)) {
                if ((Integer)add.invoke(a,part)==0) throw new IllegalArgumentException("Cannot load module split: "+part);
            }
            return new XModuleResources(a,original==null?Resources.getSystem():original);
        }catch(ReflectiveOperationException e){throw new IllegalStateException("Module resources unavailable",e);}
    }
    public XResForwarder fwd(int id){return new XResForwarder(this,id);}
}
