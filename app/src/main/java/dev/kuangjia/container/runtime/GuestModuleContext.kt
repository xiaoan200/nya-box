package dev.kuangjia.container.runtime

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Resources

internal class GuestModuleContext(base: Context, info: ApplicationInfo, loader: ClassLoader, resources: Resources) :
    GuestContext(base, info, loader, resources) {
    override fun getApplicationContext(): Context = this
    override fun newConfigurationContext(resources: Resources): GuestContext =
        GuestModuleContext(this, applicationInfo, classLoader, resources)
}
