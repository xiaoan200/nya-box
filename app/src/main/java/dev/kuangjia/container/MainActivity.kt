package dev.kuangjia.container

import android.animation.ValueAnimator
import android.content.*
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.*
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textview.MaterialTextView
import android.text.Editable
import android.text.TextWatcher
import dev.kuangjia.container.store.InstalledApk
import dev.kuangjia.container.store.PackageRecord

class MainActivity : ManagerActivity() {
    private lateinit var model: ManagerModel
    private lateinit var themeTransition: ManagerThemeTransition
    private var themeReveal: ManagerThemeReveal?=null
    private var themeChanging=false
    private lateinit var toolbar: MaterialToolbar
    private lateinit var searchBar: ManagerSearchBar
    private var renderedSearchPage: ManagerPage?=null
    private lateinit var navigation: BottomNavigationView
    private lateinit var pager: ViewPager2
    private lateinit var content: FrameLayout
    private lateinit var fab: ExtendedFloatingActionButton
    private lateinit var status: TextView
    private lateinit var progress: LinearProgressIndicator
    private val pages=Pages()
    private val pageViews=linkedMapOf<ManagerPage,PageHolder>()
    private var pageChange: ViewPager2.OnPageChangeCallback?=null
    private var syncingPager=false
    private var detailView: ScrollView?=null
    private var shownDetail: String?=null
    private var syncingNavigation=false
    private var dialog: androidx.appcompat.app.AlertDialog?=null
    private var installedDialog: androidx.appcompat.app.AlertDialog?=null
    private var installedList: InstalledCards?=null
    private var installedStatus: TextView?=null
    private var installedRefresh: MaterialButton?=null
    private val importer=registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) model.importApks(uris) }
    private val exporter=registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> if(uri!=null) model.export(uri) else model.exportText=null }
    private fun dp(value: Int)=(value*resources.displayMetrics.density).toInt()
    private fun color(id: Int)=getColor(id)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false)
        model=ViewModelProvider(this)[ManagerModel::class.java]
        themeTransition=ViewModelProvider(this)[ManagerThemeTransition::class.java]
        if(state!=null) {
            model.page=ManagerPage.restore(state.getString("manager-page"), if(state.containsKey("page")) state.getInt("page") else null)
            for(page in ManagerPage.entries) {
                model.scrollStates[page]=state.getParcelable<Parcelable>("scroll-${page.name}") ?: model.scrollStates[page]
            }
            for((page,search) in model.searches) if(state.containsKey("search-open-${page.name}")) {
                search.expanded=state.getBoolean("search-open-${page.name}")
                search.query=state.getString("search-query-${page.name}").orEmpty()
            }
            if(!state.containsKey("manager-page")) for(i in 0..2) {
                val page=ManagerPage.restore(null,i)
                model.scrollStates[page]=state.getParcelable<Parcelable>("scroll$i") ?: model.scrollStates[page]
            }
        }
        buildShell()
        model.changed.observe(this) { update() }
        model.ensureLoaded()
        showThemeReveal()
        window.decorView.post { offerCommonPermissions() }
    }
    override fun canNavigateBack() = ::model.isInitialized && (model.detail!=null || model.page!=ManagerPage.HOME)
    override fun navigateBack() {
        themeReveal?.finish()
        when {
            model.detail!=null -> model.closeDetail()
            model.searches[model.page]?.expanded==true -> toggleSearch()
            model.page!=ManagerPage.HOME -> selectPage(ManagerPage.HOME)
            else -> finish()
        }
    }
    override fun onResume() { super.onResume(); if(::model.isInitialized) model.refreshExitInfo() }
    override fun onStop() { themeReveal?.finish(); super.onStop() }
    override fun onSaveInstanceState(out: Bundle) {
        rememberScroll(); out.putString("manager-page",model.page.name)
        for(page in ManagerPage.entries) out.putParcelable("scroll-${page.name}",model.scrollStates[page])
        for((page,search) in model.searches) {
            out.putBoolean("search-open-${page.name}",search.expanded)
            out.putString("search-query-${page.name}",search.query)
        }
        super.onSaveInstanceState(out)
    }
    override fun onDestroy() {
        themeReveal?.finish()
        if(::searchBar.isInitialized) TransitionManager.endTransitions(searchBar.parent as ViewGroup)
        if (!isChangingConfigurations && ::themeTransition.isInitialized) themeTransition.clear()
        rememberScroll()
        pageChange?.let { pager.unregisterOnPageChangeCallback(it) }; pageChange=null
        pageViews.clear()
        if (isFinishing && ::model.isInitialized) model.installedApps.close()
        installedDialog?.dismiss(); dialog?.dismiss(); super.onDestroy()
    }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun text(value: String,size: Float=14f,secondary: Boolean=false)=MaterialTextView(this).apply {
        text=value; textSize=size; setTextColor(color(if(secondary) R.color.ui_onSurfaceVariant else R.color.ui_onSurface))
        setPadding(0,dp(4),0,dp(4))
    }
    private fun action(title: String,filled: Boolean=false,click: ()->Unit)=MaterialButton(this,null,
        if(filled) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.borderlessButtonStyle).apply {
        text=title; isAllCaps=false; minHeight=dp(48); setOnClickListener { if(!model.busy) click() }; isEnabled=!model.busy
    }
    private fun buildShell() {
        val root=column().apply { setBackgroundColor(color(R.color.ui_surface)); isFocusableInTouchMode=true }
        toolbar=MaterialToolbar(this).apply { title="框架"; minimumHeight=dp(80) }
        root.addView(toolbar,LinearLayout.LayoutParams(-1,-2))
        searchBar=ManagerSearchBar(this).apply {
            visibility=View.GONE
            onQueryChanged={ query ->
                model.searches[model.page]?.let { search ->
                    if(search.query!=query) { search.query=query; refreshSearchResults() }
                }
            }
            onSubmit={ hideSearchKeyboard() }
        }
        root.addView(searchBar,LinearLayout.LayoutParams(-1,-2).apply { setMargins(dp(18),dp(8),dp(18),dp(12)) })
        progress=LinearProgressIndicator(this).apply { isIndeterminate=true }
        root.addView(progress,LinearLayout.LayoutParams(-1,dp(3)))
        status=text("",13f,true).apply { setPadding(dp(24),dp(4),dp(24),dp(4)); accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
        root.addView(status)
        content=FrameLayout(this)
        pager=ViewPager2(this).apply {
            adapter=pages; orientation=ViewPager2.ORIENTATION_HORIZONTAL
            offscreenPageLimit=1; isSaveEnabled=false
        }
        content.addView(pager,FrameLayout.LayoutParams(-1,-1))
        pager.setCurrentItem(model.page.position,false)
        pageChange=object: ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if(syncingPager || model.detail!=null) return
                model.page=ManagerPage.fromPosition(position)
                renderPageShell()
            }
        }.also { pager.registerOnPageChangeCallback(it) }
        fab=ExtendedFloatingActionButton(this).apply {
            text="导入 APK"; setIconResource(R.drawable.ic_add)
            setOnClickListener { if(!model.busy) chooseImportSource() }
        }
        content.addView(fab,FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.END).apply { setMargins(dp(20),dp(16),dp(20),dp(20)) })
        root.addView(content,LinearLayout.LayoutParams(-1,0,1f))
        navigation=BottomNavigationView(this).apply {
            setBackgroundColor(color(R.color.ui_surface))
            val itemColors=android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf()),
                intArrayOf(color(R.color.ui_onPrimaryContainer),color(R.color.ui_onSurfaceVariant)))
            itemIconTintList=itemColors; itemTextColor=itemColors
            itemActiveIndicatorColor=android.content.res.ColorStateList.valueOf(color(R.color.ui_primaryContainer))
            menu.add(0,ManagerPage.HOME.menuId,0,"首页").setIcon(R.drawable.ic_home)
            menu.add(0,ManagerPage.APPS.menuId,1,"应用").setIcon(R.drawable.ic_apps)
            menu.add(0,ManagerPage.MODULES.menuId,2,"模块").setIcon(R.drawable.ic_modules)
            menu.add(0,ManagerPage.SETTINGS.menuId,3,"设置").setIcon(R.drawable.ic_settings)
            labelVisibilityMode=com.google.android.material.navigation.NavigationBarView.LABEL_VISIBILITY_LABELED
            itemIconSize=dp(25)
            setOnItemSelectedListener { if(!syncingNavigation) selectPage(ManagerPage.fromMenu(it.itemId)); true }
        }
        root.addView(navigation,LinearLayout.LayoutParams(-1,-2)); setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view,insets ->
            val bars=insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val keyboard=insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left,bars.top,bars.right,maxOf(bars.bottom,keyboard.bottom)); WindowInsetsCompat.CONSUMED
        }
        val light=resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window,root).apply { isAppearanceLightStatusBars=light; isAppearanceLightNavigationBars=light }
    }
    private fun rememberScroll() { pageViews.values.forEach { it.saveScroll() } }
    private fun selectPage(page: ManagerPage) {
        if(model.page==page && pager.currentItem==page.position && model.detail==null) return
        rememberScroll(); model.page=page
        if(model.detail!=null) model.closeDetail() else {
            syncPager(true)
            renderPageShell()
        }
    }
    private fun syncPager(smooth: Boolean) {
        if(pager.currentItem==model.page.position) return
        syncingPager=true
        try { pager.setCurrentItem(model.page.position,smooth) } finally { syncingPager=false }
    }
    private fun update() {
        if(isDestroyed) return
        progress.visibility=if(model.busy) View.VISIBLE else View.GONE
        status.text=model.message; status.visibility=if(model.message.isBlank()) View.GONE else View.VISIBLE
        fab.isEnabled=!model.busy
        updateInstalledApps()
        model.pendingStart?.let { intent ->
            val error=runCatching { startActivity(intent) }.exceptionOrNull()?.toString()
            model.delivered(error); return
        }
        pager.isUserInputEnabled=!model.busy && model.detail==null && !model.installedApps.isOpen
        pageViews.values.forEach { it.render() }
        if(model.detail!=null) { showDetail(); return }
        if(detailView!=null) { content.removeView(detailView); detailView=null; shownDetail=null }
        pager.visibility=View.VISIBLE
        syncPager(false)
        renderPageShell()
        if(model.choice!=null && dialog?.isShowing!=true) {
            val choice=model.choice!!
            dialog=ManagerDialogBuilder(this).setTitle("选择启动入口").setItems(choice.labels.toTypedArray()) { _,index ->
                model.choice=null; model.launch(choice.name,component=choice.components[index],purpose=choice.purpose)
            }.setNegativeButton("取消") { _,_-> model.choice=null }.setOnCancelListener { model.choice=null }.show()
        }
        if(model.showHistory && dialog?.isShowing!=true) {
            model.showHistory=false
            dialog=ManagerDialogBuilder(this).setTitle("历史会话 · 最新在前")
                .setItems(model.history.toTypedArray()) { _,i -> model.diagnostics(model.history[i]) }
                .setPositiveButton("关闭",null).apply { if(model.history.isEmpty()) setMessage("暂无历史会话") }.show()
        }
    }
    private fun renderPageShell() {
        if(!::navigation.isInitialized || model.detail!=null) return
        refreshBackNavigation()
        toolbar.navigationIcon=null; toolbar.menu.clear()
        val home=model.page==ManagerPage.HOME
        if(model.page!=ManagerPage.SETTINGS) toolbar.menu.add(if(home) "刷新状态" else "刷新列表").apply {
            isEnabled=!model.busy
            setOnMenuItemClickListener { if(home) model.refreshExitInfo() else model.refresh(); true }
        }
        model.searches[model.page]?.let { search ->
            toolbar.menu.add(0,R.id.manager_search_action,0,getString(if(search.expanded) R.string.manager_search_close else searchHint())).apply {
                setIcon(R.drawable.ic_search); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                iconTintList=android.content.res.ColorStateList.valueOf(color(R.color.ui_onSurfaceVariant))
                setOnMenuItemClickListener { toggleSearch(); true }
            }
        }
        val dark=resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        if(model.page!=ManagerPage.SETTINGS) toolbar.menu.add(0,R.id.quick_theme_toggle,1,if(dark) "切换到浅色模式" else "切换到深色模式").apply {
            setIcon(R.drawable.ic_moon); setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            iconTintList=android.content.res.ColorStateList.valueOf(color(R.color.ui_onSurfaceVariant))
            isEnabled=!model.busy; setOnMenuItemClickListener {
                toggleTheme(); true
            }
        }
        toolbar.title=when(model.page) { ManagerPage.HOME -> "框架"; ManagerPage.APPS -> "应用"; ManagerPage.MODULES -> "模块"; ManagerPage.SETTINGS -> "设置" }
        toolbar.subtitle=when(model.page) {
            ManagerPage.HOME -> "框架状态与运行环境"
            ManagerPage.APPS -> "你的应用，独立管理"
            ManagerPage.MODULES -> "选择作用域，让模块生效"
            ManagerPage.SETTINGS -> "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        }
        toolbar.setTitleTextAppearance(this,if(model.page==ManagerPage.SETTINGS) R.style.TextAppearance_Nya_SettingsTitle else R.style.TextAppearance_Kuangjia_PageTitle)
        toolbar.minimumHeight=dp(80)
        toolbar.layoutParams=toolbar.layoutParams.apply { height=ViewGroup.LayoutParams.WRAP_CONTENT }
        toolbar.setPadding(0,0,0,0)
        toolbar.titleMarginTop=0; toolbar.titleMarginBottom=0
        renderSearch()
        navigation.visibility=View.VISIBLE
        fab.visibility=if(model.page==ManagerPage.APPS || model.page==ManagerPage.MODULES) View.VISIBLE else View.GONE
        if(navigation.selectedItemId!=model.page.menuId) {
            syncingNavigation=true
            try { navigation.selectedItemId=model.page.menuId } finally { syncingNavigation=false }
        }
        val badge=navigation.getOrCreateBadge(ManagerPage.MODULES.menuId)
        badge.isVisible=model.inventory.enabledModules?.let { it>0 } == true
        model.inventory.enabledModules?.let { badge.number=it }
    }
    private fun searchHint()=if(model.page==ManagerPage.MODULES) R.string.manager_search_modules else R.string.manager_search_apps
    private fun renderSearch() {
        val search=model.searches[model.page]
        val visible=search?.expanded==true && model.detail==null
        if(renderedSearchPage!=model.page || !visible) hideSearchKeyboard()
        renderedSearchPage=model.page
        searchBar.bind(search?.query.orEmpty(),getString(searchHint()))
        searchBar.visibility=if(visible) View.VISIBLE else View.GONE
    }
    private fun hideSearchKeyboard() {
        if(searchBar.input.hasFocus()) {
            WindowCompat.getInsetsController(window,searchBar.input).hide(WindowInsetsCompat.Type.ime())
            searchBar.input.clearFocus()
        }
    }
    private fun toggleSearch() {
        val search=model.searches[model.page] ?: return
        if(content.isLaidOut && ValueAnimator.areAnimatorsEnabled()) {
            TransitionManager.beginDelayedTransition(searchBar.parent as ViewGroup,
                TransitionSet().addTransition(ChangeBounds()).addTransition(Fade())
                    .addTarget(searchBar).addTarget(content).setDuration(180))
        }
        if(search.expanded) search.close() else search.expanded=true
        refreshSearchResults()
        renderPageShell()
        if(search.expanded) {
            searchBar.input.requestFocus()
            WindowCompat.getInsetsController(window,searchBar.input).show(WindowInsetsCompat.Type.ime())
        }
    }
    private fun refreshSearchResults() {
        val holder=pageViews[model.page]
        holder?.list?.stopScroll()
        model.scrollStates.remove(model.page)
        holder?.render()
        holder?.list?.scrollToPosition(0)
    }
    private fun chooseImportSource() {
        dialog=ManagerDialogBuilder(this).setTitle("导入 APK")
            .setItems(arrayOf("已安装应用", "文件管理器（APK 多选，APKS / XAPK / APKM 单选）")) { _,index ->
                if (!model.busy) {
                    if (index == 0) model.showInstalledApps()
                    // File providers frequently classify APKM/XAPK as octet-stream or omit MIME.
                    else importer.launch(arrayOf("*/*"))
                }
            }.setNegativeButton("取消",null).show()
    }
    private fun updateInstalledApps() {
        val selection=model.installedApps
        if (!selection.isOpen) {
            installedDialog?.dismiss(); installedDialog=null
            installedList=null; installedStatus=null; installedRefresh=null
            return
        }
        if (installedDialog == null) {
            val body=column().apply { setPadding(dp(20),dp(8),dp(20),dp(8)) }
            body.addView(text("只导入 APK，不复制应用数据；应用和模块会自动分类。",13f,true))
            val search=EditText(this).apply {
                hint="搜索名称或包名"; isSingleLine=true; setText(selection.query)
                inputType=android.text.InputType.TYPE_CLASS_TEXT
            }
            body.addView(search,LinearLayout.LayoutParams(-1,-2))
            search.addTextChangedListener(object: TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    model.filterInstalledApps(s?.toString().orEmpty(),selection.showSystem)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            body.addView(MaterialSwitch(this).apply {
                text="显示系统应用"; minHeight=dp(48); isChecked=selection.showSystem
                setOnCheckedChangeListener { _,checked -> model.filterInstalledApps(selection.query,checked) }
            })
            installedStatus=text("",13f,true); body.addView(installedStatus)
            installedRefresh=action("刷新已安装列表") { model.refreshInstalledApps() }
            body.addView(installedRefresh)
            installedList=InstalledCards()
            body.addView(RecyclerView(this).apply {
                layoutManager=LinearLayoutManager(this@MainActivity); adapter=installedList
                clipToPadding=false
            },LinearLayout.LayoutParams(-1,(resources.displayMetrics.heightPixels/3).coerceAtLeast(dp(120))))
            installedDialog=ManagerDialogBuilder(this).setTitle("选择已安装应用").setView(body)
                .setNegativeButton("取消") { _,_-> model.closeInstalledApps() }
                .setOnCancelListener { model.closeInstalledApps() }.create()
            installedDialog!!.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            installedDialog!!.show()
        }
        val rows=selection.visible()
        installedList?.refresh(rows)
        installedStatus?.text=when {
            selection.loading -> "正在读取已安装应用…"
            selection.error != null -> selection.error
            rows.isEmpty() -> "没有匹配的应用，可修改搜索或显示系统应用。"
            else -> "${rows.size} 个应用 · 拆分包将整组导入"
        }
        installedRefresh?.isEnabled=!model.busy
        val canCancel=!model.busy || selection.loading
        installedDialog?.setCancelable(canCancel)
        installedDialog?.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.isEnabled=canCancel
    }
    private inner class InstalledHolder(val body: LinearLayout): RecyclerView.ViewHolder(body)
    private inner class InstalledCards: RecyclerView.Adapter<InstalledHolder>() {
        var rows=emptyList<InstalledApk>()
        fun refresh(items: List<InstalledApk>) {
            if (rows === items) { if(items.isNotEmpty()) notifyItemRangeChanged(0,items.size); return }
            val removed=rows.size; rows=emptyList()
            if(removed>0) notifyItemRangeRemoved(0,removed)
            rows=items
            if(items.isNotEmpty()) notifyItemRangeInserted(0,items.size)
        }
        override fun getItemCount()=rows.size
        override fun onCreateViewHolder(parent: ViewGroup,type: Int): InstalledHolder = InstalledHolder(
            LinearLayout(this@MainActivity).apply {
                gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(72); setPadding(dp(4),dp(8),dp(4),dp(8))
                layoutParams=RecyclerView.LayoutParams(-1,-2)
            })
        override fun onBindViewHolder(holder: InstalledHolder,position: Int) {
            val item=rows[position]; val enabled=item.supported && !model.busy
            holder.body.removeAllViews()
            holder.body.alpha=if(enabled) 1f else 0.5f
            holder.body.isEnabled=enabled; holder.body.isClickable=enabled; holder.body.isFocusable=enabled
            holder.body.contentDescription="${item.label}，${item.name}，${item.description}"
            holder.body.addView(ImageView(this@MainActivity).apply {
                setImageDrawable(item.icon ?: androidx.appcompat.content.res.AppCompatResources.getDrawable(this@MainActivity,R.drawable.ic_apps))
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },LinearLayout.LayoutParams(dp(40),dp(40)).apply { marginEnd=dp(12) })
            holder.body.addView(column().apply {
                addView(text(item.label,16f)); addView(text(item.name,12f,true))
                addView(text("版本 ${item.version.ifBlank { item.code.toString() }} · ${item.description}${if(item.system) " · 系统应用" else ""}",12f,true))
            },LinearLayout.LayoutParams(0,-2,1f))
            holder.body.setOnClickListener { if(item.supported && !model.busy) model.importInstalledApk(item) }
        }
    }
    private fun showDetail() {
        refreshBackNavigation()
        val report=model.detail ?: return
        renderSearch()
        if(detailView==null) {
            rememberScroll()
            pager.isUserInputEnabled=false
            syncingPager=true
            try { pager.setCurrentItem(model.page.position,false) } finally { syncingPager=false }
            pager.visibility=View.GONE
            detailView=ScrollView(this)
            content.addView(detailView,FrameLayout.LayoutParams(-1,-1))
        }
        if(shownDetail!=report) {
            shownDetail=report
            val log=text(report,12f).apply { typeface=Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(dp(20),dp(16),dp(20),dp(24)) }
            detailView!!.removeAllViews(); detailView!!.addView(log)
        }
        fab.visibility=View.GONE; navigation.visibility=View.GONE
        toolbar.title=model.detailTitle; toolbar.subtitle="完整会话记录"
        toolbar.setTitleTextAppearance(this,R.style.TextAppearance_Kuangjia_PageTitle)
        toolbar.minimumHeight=dp(80)
        toolbar.layoutParams=toolbar.layoutParams.apply { height=ViewGroup.LayoutParams.WRAP_CONTENT }; toolbar.setPadding(0,0,0,0)
        toolbar.setNavigationIcon(R.drawable.ic_back); toolbar.navigationContentDescription=if(model.page==ManagerPage.HOME) "返回首页" else "返回上一页"
        toolbar.setNavigationOnClickListener { model.closeDetail() }
        toolbar.menu.clear()
        toolbar.menu.add("复制").setOnMenuItemClickListener {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("容器诊断",report)); true
        }
        toolbar.menu.add("导出").apply { setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM) }.setOnMenuItemClickListener {
            model.exportText=report; exporter.launch("kuangjia-${BuildConfig.VERSION_NAME}-diagnostics.txt"); true
        }
    }
    private inner class PageHolder(val list: RecyclerView): RecyclerView.ViewHolder(list) {
        var page: ManagerPage?=null
        var cards: Cards?=null
        private var restored=false
        fun bind(value: ManagerPage) {
            if(page!=value) {
                saveScroll()
                page=value; restored=false
                list.layoutManager=LinearLayoutManager(this@MainActivity)
                cards=Cards(value); list.adapter=cards
                list.tag="manager-page-${value.name}"
                list.clearOnScrollListeners()
                list.addOnScrollListener(object: RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(recyclerView: RecyclerView,newState: Int) {
                        if(newState==RecyclerView.SCROLL_STATE_IDLE) saveScroll()
                    }
                })
            }
            val importPage=value==ManagerPage.APPS || value==ManagerPage.MODULES
            list.setPadding(dp(18),dp(8),dp(18),if(importPage) dp(104) else dp(24))
            pageViews[value]=this
            render()
        }
        fun render() {
            val value=page ?: return
            val cardAdapter=cards ?: return
            cardAdapter.refresh()
            val importPage=value==ManagerPage.APPS || value==ManagerPage.MODULES
            if(!restored && (!importPage || model.inventory.applications!=null)) {
                model.scrollStates[value]?.let { list.layoutManager?.onRestoreInstanceState(it) }
                restored=true
            }
        }
        fun saveScroll() {
            val value=page ?: return
            if(restored) model.scrollStates[value]=list.layoutManager?.onSaveInstanceState()
        }
    }
    private inner class Pages: RecyclerView.Adapter<PageHolder>() {
        init { setHasStableIds(true) }
        override fun getItemCount()=ManagerPage.entries.size
        override fun getItemId(position: Int)=ManagerPage.fromPosition(position).menuId.toLong()
        override fun onCreateViewHolder(parent: ViewGroup,type: Int): PageHolder = PageHolder(RecyclerView(this@MainActivity).apply {
            layoutManager=LinearLayoutManager(this@MainActivity)
            layoutParams=RecyclerView.LayoutParams(-1,-1); clipToPadding=false; isSaveEnabled=false
        })
        override fun onBindViewHolder(holder: PageHolder,position: Int) {
            val page=ManagerPage.fromPosition(position)
            if(holder.page!=page) holder.page?.let { if(pageViews[it]===holder) pageViews.remove(it) }
            holder.bind(page)
        }
        override fun onViewRecycled(holder: PageHolder) {
            holder.saveScroll()
            holder.page?.let { if(pageViews[it]===holder) pageViews.remove(it) }
            super.onViewRecycled(holder)
        }
    }
    private inner class Holder(val card: MaterialCardView,val body: LinearLayout): RecyclerView.ViewHolder(card) {
        var settingPosition = RecyclerView.NO_POSITION
        var preference: PreferenceViews.Row? = null
    }
    private inner class Cards(val page: ManagerPage): RecyclerView.Adapter<Holder>() {
        var rows=emptyList<ManagerItem>(); private set
        private var renderedBusy=model.busy
        private var renderedQuery=""
        fun refresh() {
            val previousCount=itemCount
            val previousRows=rows
            val busyChanged=renderedBusy!=model.busy
            renderedBusy=model.busy
            val search=model.searches[page]
            val query=search?.term.orEmpty()
            val queryChanged=renderedQuery!=query
            renderedQuery=query
            rows=search?.filter(model.items,page).orEmpty()
            val currentCount=itemCount
            val common=minOf(previousCount,currentCount)
            if(common>0) {
                if(page==ManagerPage.SETTINGS) notifyItemRangeChanged(0,common,ManagerPage.SETTINGS)
                else if(page==ManagerPage.HOME || busyChanged || (queryChanged && rows.isEmpty())) notifyItemRangeChanged(0,common)
                else for(index in 0 until common) if(previousRows.getOrNull(index)!=rows.getOrNull(index)) notifyItemChanged(index)
            }
            if(previousCount>currentCount) notifyItemRangeRemoved(currentCount,previousCount-currentCount)
            if(currentCount>previousCount) notifyItemRangeInserted(previousCount,currentCount-previousCount)
        }
        override fun getItemCount()=when(page) {
            ManagerPage.HOME -> 5
            ManagerPage.SETTINGS -> 16
            else -> rows.size.coerceAtLeast(1)
        }
        override fun onCreateViewHolder(parent: ViewGroup,type: Int): Holder {
            val body=column().apply { val gap=if(appearance.compact) 10 else 16; setPadding(dp(20),dp(gap),dp(20),dp(gap)) }
            val card=MaterialCardView(this@MainActivity).apply {
                radius=dp(24).toFloat(); cardElevation=0f; strokeWidth=0
                setCardBackgroundColor(color(R.color.ui_card))
                layoutParams=RecyclerView.LayoutParams(-1,-2).apply { bottomMargin=dp(12) }
                addView(body)
            }
            return Holder(card,body)
        }
        override fun onBindViewHolder(holder: Holder,position: Int,payloads: MutableList<Any>) {
            if(page==ManagerPage.SETTINGS && holder.settingPosition==position &&
                payloads.contains(ManagerPage.SETTINGS)) {
                bindSettingState(holder,position)
            } else onBindViewHolder(holder,position)
        }
        override fun onBindViewHolder(holder: Holder,position: Int) {
            holder.settingPosition=RecyclerView.NO_POSITION; holder.preference=null
            val body=holder.body; body.removeAllViews(); holder.card.setOnClickListener(null)
            holder.card.isClickable=false; holder.card.isFocusable=false
            val verticalGap=if(appearance.compact) 10 else 16
            body.setPadding(dp(20),dp(verticalGap),dp(20),dp(verticalGap))
            holder.card.setCardBackgroundColor(color(R.color.ui_card))
            if(page==ManagerPage.HOME) { home(holder,position); return }
            if(page==ManagerPage.SETTINGS) { settings(holder,position); return }
            if(rows.isEmpty()) {
                body.setPadding(dp(24),dp(48),dp(24),dp(48))
                val searching=model.searches[page]?.term?.isNotEmpty()==true
                body.addView(ImageView(this@MainActivity).apply { setImageResource(if(searching) R.drawable.ic_search else if(page==ManagerPage.APPS) R.drawable.ic_apps else R.drawable.ic_modules); imageTintList=android.content.res.ColorStateList.valueOf(color(R.color.ui_primary)) },LinearLayout.LayoutParams(-1,dp(56)))
                val title=if(searching) getString(if(page==ManagerPage.APPS) R.string.manager_search_no_apps else R.string.manager_search_no_modules)
                    else if(page==ManagerPage.APPS) "还没有应用" else "还没有模块"
                body.addView(text(title,24f).apply { gravity=Gravity.CENTER })
                body.addView(text(if(searching) getString(R.string.manager_search_empty_hint) else "点击右下角「导入 APK」开始添加",14f,true).apply { gravity=Gravity.CENTER }); return
            }
            body.setPadding(dp(20),dp(16),dp(20),dp(16))
            val item=rows[position]; val record=item.record
            val header=LinearLayout(this@MainActivity).apply { gravity=Gravity.CENTER_VERTICAL }
            header.addView(ImageView(this@MainActivity).apply { setImageDrawable(item.icon ?: getDrawable(R.drawable.ic_apps)); importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },LinearLayout.LayoutParams(dp(48),dp(48)).apply { marginEnd=dp(14) })
            header.addView(column().apply {
                addView(text(item.title,20f).apply { setTypeface(typeface,Typeface.BOLD) })
                addView(text(record.version + (record.apkSet?.let { " · 基础包 + ${it.parts.size-1} 个拆分包" } ?: ""),12f,true))
            },LinearLayout.LayoutParams(0,-2,1f))
            header.addView(action("",false) { more(item,header) }.apply { setIconResource(R.drawable.ic_more); contentDescription="${item.title}的更多操作"; minWidth=dp(48); minimumWidth=dp(48); setPadding(dp(12),0,dp(12),0) },LinearLayout.LayoutParams(dp(48),dp(48)))
            body.addView(header); body.addView(text(item.entry,13f,true))
            if(record.module==null) body.addView(action("启动",true) { model.launch(record.name) }.apply { setIconResource(R.drawable.ic_play) },LinearLayout.LayoutParams(-1,-2))
            else {
                val switch=MaterialSwitch(this@MainActivity).apply {
                    text=if(record.enabled) "已启用" else "已禁用"; minHeight=dp(48); isChecked=record.enabled; isEnabled=!model.busy
                    setOnCheckedChangeListener { _,checked -> model.configure(record,checked,record.selected) }
                }
                body.addView(switch)
                body.addView(action("设置作用域") { scope(item) })
                holder.card.setOnClickListener { if(!model.busy) scope(item) }
            }
        }
    }
    private fun more(item: ManagerItem,anchor: View) {
        val popup=androidx.appcompat.widget.PopupMenu(this,anchor)
        if(item.record.module==null) popup.menu.add("选择启动入口").setOnMenuItemClickListener { model.launch(item.record.name,true); true }
        else popup.menu.add("打开模块设置").setOnMenuItemClickListener { model.launch(item.record.name,purpose=dev.kuangjia.container.store.LaunchPurpose.MODULE_SETTINGS); true }
        popup.menu.add("应用详情").setOnMenuItemClickListener {
            val record = item.record
            val message = buildString {
                append("${record.name}\n版本 ${record.version}\nABI ${record.abis.joinToString().ifEmpty { "无原生库" }}\n基础包 SHA-256\n${record.sha256}")
                record.apkSet?.let { set ->
                    append("\n\n整组 SHA-256\n${set.id}")
                    for (part in set.parts.drop(1)) append("\n${if (part.feature) "功能" else "配置"} · ${part.name} · ${part.bytes} 字节")
                }
            }
            dialog=ManagerDialogBuilder(this).setTitle(item.title).setMessage(message).setPositiveButton("关闭",null).show(); true
        }
        popup.menu.add("卸载").setOnMenuItemClickListener {
            dialog=ManagerDialogBuilder(this).setTitle("卸载 ${item.title}？").setMessage("将删除该应用的容器数据，此操作无法撤销。")
                .setNegativeButton("取消",null).setPositiveButton("卸载") { _,_->model.remove(item.record) }.show(); true
        }
        popup.show()
    }
    private fun scope(item: ManagerItem) {
        val record=item.record; val spec=record.module ?: return
        val choices=model.items.filter { it.record.module==null && (!spec.staticScope || it.record.name in spec.declared) }
        if(choices.isEmpty()) { dialog=ManagerDialogBuilder(this).setTitle("暂无可选应用").setMessage("请先导入模块声明支持的应用。\n${spec.declared.joinToString("\n")}").setPositiveButton("知道了",null).show(); return }
        val checked=choices.map { it.record.name in record.selected }.toBooleanArray()
        dialog=ManagerDialogBuilder(this).setTitle("${item.title} · 作用域")
            .setMultiChoiceItems(choices.map { "${it.title}\n${it.record.name}" }.toTypedArray(),checked) { _,i,value -> checked[i]=value }
            .setNegativeButton("取消",null).setPositiveButton("保存") { _,_-> model.configure(record,record.enabled,choices.filterIndexed { i,_->checked[i] }.map { it.record.name }.toSet()) }.show()
    }
    private fun toggleTheme() {
        if(themeChanging || themeReveal!=null || model.busy || isFinishing || isDestroyed) return
        themeChanging=true
        rememberScroll()
        val dark=resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val targetMode=if(dark) 1 else 2
        themeTransition.capture(findViewById(android.R.id.content),toolbar.findViewById(R.id.quick_theme_toggle),targetMode)
        updateManagerPreferences { putInt("theme",targetMode) }
    }
    private fun showThemeReveal() {
        val frame=themeTransition.take(appearance.mode) ?: return
        val host=findViewById<FrameLayout>(android.R.id.content)
        val overlay=ManagerThemeReveal(this,frame) { if(themeReveal===it) themeReveal=null }
        themeReveal=overlay
        host.addView(overlay,FrameLayout.LayoutParams(-1,-1))
    }
    private fun offerCommonPermissions() {
        if(isFinishing || isDestroyed || model.detail!=null || dialog?.isShowing==true) return
        val store=ManagerPreferences.store(this)
        val commonOffered=store.getBoolean("common-permissions-offered",false)
        val overlayOffered=store.getBoolean("overlay-permission-offered",false)
        val missing=ManagerPermissions.missing(ManagerPermissions.groups(Build.VERSION.SDK_INT)) {
            checkSelfPermission(it)==android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        val requestCommon=!commonOffered && missing.isNotEmpty()
        val requestOverlay=!overlayOffered && !android.provider.Settings.canDrawOverlays(this)
        store.edit().putBoolean("common-permissions-offered",true).putBoolean("overlay-permission-offered",true).apply()
        if(!requestCommon && !requestOverlay) return
        val message=when {
            requestCommon && requestOverlay -> "导入的应用或模块可能需要通知、存储、相机等常用权限和悬浮窗权限。点击申请后会依次处理。也可稍后在设置中按需申请。"
            requestOverlay -> "导入的应用或模块可能需要悬浮窗权限。点击申请后会打开系统设置；也可稍后在设置中申请。"
            else -> "为导入应用申请通知、存储、相机、麦克风、位置、附近设备和电话状态权限。也可稍后在设置中按需申请。"
        }
        dialog=ManagerDialogBuilder(this).setTitle(if(requestOverlay) "申请应用权限" else "申请常用权限")
            .setMessage(message)
            .setNegativeButton("稍后",null).setPositiveButton("申请") { _,_->
                startActivity(Intent(this,PermissionsActivity::class.java)
                    .putExtra("request-common-permissions",requestCommon)
                    .putExtra("request-overlay-permission",requestOverlay))
            }.show()
    }
    private fun showTheme() { startActivity(Intent(this,ThemeSettingsActivity::class.java)) }
    private fun showAbout() {
        startActivity(Intent(this,AboutActivity::class.java))
    }
    private fun home(holder: Holder,index: Int) {
        val body=holder.body
        when(index) {
            0 -> {
                holder.card.setCardBackgroundColor(color(R.color.ui_primaryContainer))
                body.setPadding(dp(20),dp(16),dp(20),dp(16))
                val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=dp(48) }
                row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_check_circle); imageTintList=android.content.res.ColorStateList.valueOf(color(R.color.ui_onPrimaryContainer)) },LinearLayout.LayoutParams(dp(29),dp(29)).apply { marginEnd=dp(16) })
                row.addView(column().apply {
                    addView(text("管理器已启动",21f).apply { setTextColor(color(R.color.ui_onPrimaryContainer)) })
                    addView(text(if(BuildConfig.DEBUG) "${BuildConfig.VERSION_NAME} · 调试版" else BuildConfig.VERSION_NAME,13f,true).apply {
                        setTextColor(color(R.color.ui_onPrimaryContainer))
                    })
                },LinearLayout.LayoutParams(0,-2,1f))
                row.addView(text("API 102",13f).apply {
                    setTextColor(color(R.color.ui_onPrimary)); setPadding(dp(8),dp(5),dp(8),dp(5))
                    background=android.graphics.drawable.GradientDrawable().apply { setColor(color(R.color.ui_primary)); cornerRadius=dp(5).toFloat() }
                })
                body.addView(row)
            }
            1 -> {
                body.setPadding(0,0,0,0)
                val stats=LinearLayout(this)
                val inventory=model.inventory
                fun statistic(label: String,number: Int?,suffix: String,page: ManagerPage,icon: Int): LinearLayout = column().apply {
                    setPadding(dp(20),dp(12),dp(20),dp(12)); minimumHeight=dp(80)
                    val title=LinearLayout(this@MainActivity).apply { gravity=Gravity.CENTER_VERTICAL }
                    title.addView(ImageView(this@MainActivity).apply { setImageResource(icon); imageTintList=android.content.res.ColorStateList.valueOf(color(R.color.ui_onSurfaceVariant)) },LinearLayout.LayoutParams(dp(19),dp(19)).apply { marginEnd=dp(8) })
                    title.addView(text(label,15f,true)); addView(title)
                    val value=android.widget.TextView(this@MainActivity).apply { textSize=28f; setTextColor(color(R.color.ui_onSurface)); text=number?.toString() ?: "—" }
                    addView(value)
                    addView(text(suffix,12f,true))
                    contentDescription="$label ${number?.toString() ?: "未知"} $suffix"; isFocusable=true
                    setOnClickListener { selectPage(page) }
                }
                stats.addView(statistic("应用",inventory.applications,"个已导入",ManagerPage.APPS,R.drawable.ic_apps),LinearLayout.LayoutParams(0,-2,1f))
                stats.addView(View(this).apply { setBackgroundColor(color(R.color.ui_surface)) },LinearLayout.LayoutParams(dp(2),-1))
                stats.addView(statistic("模块",inventory.enabledModules,"个已启用",ManagerPage.MODULES,R.drawable.ic_modules),LinearLayout.LayoutParams(0,-2,1f))
                body.addView(stats)
                if(inventory.failed || inventory.applications==null) body.addView(text(when {
                    inventory.cached -> "读取失败，显示上次已加载数量"
                    inventory.failed -> "数量未知，请到应用页刷新"
                    else -> "正在读取应用与模块…"
                },12f,true).apply { setPadding(dp(20),0,dp(20),dp(12)) })
            }
            2 -> {
                fun information(label: String,value: String,last: Boolean=false) {
                    val group=column().apply { if(!last) setPadding(0,0,0,dp(10)) }
                    group.addView(text(label,17f)); group.addView(text(value,15f,true)); body.addView(group)
                }
                val state=model.runState
                val running=when(state.presence) {
                    GuestPresence.UNKNOWN -> "状态未知"
                    GuestPresence.NONE -> "未观察到应用进程"
                    GuestPresence.RUNNING -> if(state.packageName==null) "进程存在，运行应用未知" else {
                        val label=model.items.firstOrNull { it.record.name==state.packageName }?.title ?: state.packageName
                        "$label · ${if(state.purpose==dev.kuangjia.container.store.LaunchPurpose.MODULE_SETTINGS) "模块设置进程运行中" else "应用进程运行中"}"
                    }
                }
                information("运行状态",running)
                information("运行模式","免root")
                information("管理器包名",packageName)
                information("系统版本","Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
                information("设备","${Build.MANUFACTURER} ${Build.MODEL}")
                information("系统架构",Build.SUPPORTED_ABIS.joinToString(),true)
            }
            3 -> homeLink(body,"日志",R.drawable.ic_log) { model.diagnostics() }
            4 -> homeLink(body,"关于",R.drawable.ic_info) { showAbout() }
        }
    }
    private fun homeLink(body: LinearLayout,label: String,icon: Int,click: () -> Unit) {
        body.setPadding(0,0,0,0)
        body.addView(action(label) { click() }.apply {
            setIconResource(icon); iconSize=dp(25); iconPadding=dp(17); gravity=Gravity.START or Gravity.CENTER_VERTICAL
            textSize=18f; setTextColor(color(R.color.ui_onSurface)); iconTint=android.content.res.ColorStateList.valueOf(color(R.color.ui_onSurfaceVariant))
            setPadding(dp(20),dp(8),dp(20),dp(8)); minHeight=dp(64)
        },LinearLayout.LayoutParams(-1,-2))
    }
    private fun bindSettingState(holder: Holder,index: Int) {
        holder.preference?.bind(!model.busy, when(index) {
            3 -> appearance.blockObscured
            11 -> model.sampleInput
            else -> null
        })
    }
    private fun settings(holder: Holder,index: Int) {
        holder.settingPosition=index
        val ui=PreferenceViews(this)
        val body=holder.body
        body.setPadding(0,0,0,0)
        val headings=mapOf(0 to "主题",4 to "运行管理",7 to "诊断",12 to "应用")
        holder.card.layoutParams=(holder.card.layoutParams as RecyclerView.LayoutParams).apply { bottomMargin=dp(2) }
        if(index in headings) {
            holder.card.setCardBackgroundColor(android.graphics.Color.TRANSPARENT)
            body.addView(ui.heading(headings.getValue(index)))
            return
        }
        ui.shape(holder.card,index in setOf(1,5,8,13),index in setOf(3,6,11,15))
        fun row(title: String, summary: String, icon: Int, value: String?=null,
                checked: Boolean?=null, action: (() -> Unit)?=null, changed: ((Boolean) -> Unit)?=null,
                animatedToggle: Boolean=false) {
            val preference=ui.row(title,summary,icon,value,checked,!model.busy,action,changed,animatedToggle)
            holder.preference=preference
            body.addView(preference.content)
        }
        when(index) {
            1 -> row("界面风格","选择管理界面的列表间距",R.drawable.ic_style,
                if(appearance.compact) "紧凑" else "Material",action={
                    dialog=ManagerDialogBuilder(this).setTitle("界面风格")
                        .setSingleChoiceItems(arrayOf("Material · 舒展","紧凑 · 较小间距"),if(appearance.compact) 1 else 0) { d,i ->
                            d.dismiss(); updateManagerPreferences { putBoolean("compact",i==1) }
                        }.setNegativeButton("取消",null).show()
                })
            2 -> row("主题设置","主题模式、强调色、调色板风格等",R.drawable.ic_palette,action={ showTheme() })
            3 -> row("点按劫持缓解","拦截触点被悬浮窗遮挡的点击",R.drawable.ic_shield,
                checked=appearance.blockObscured,animatedToggle=true,changed={ enabled ->
                    updateManagerPreferences { putBoolean("block-obscured",enabled) }
                })
            5 -> row("停止运行中的应用","结束当前运行的导入应用",R.drawable.ic_play,action={ model.stop() })
            6 -> row("清理旧版本文件","保留当前版本、恢复基线和应用数据",R.drawable.ic_clean,action={
                dialog=ManagerDialogBuilder(this).setTitle("清理旧版本文件？")
                    .setMessage("将停止当前运行的应用，删除未被索引引用的旧 APK、临时包及已知的旧版本原生库缓存。当前版本及保留的一份更新恢复版本、游戏存档和模块设置会保留。")
                    .setNegativeButton("取消",null).setPositiveButton("停止并清理") { _,_-> model.cleanOldApks() }.show()
            })
            8 -> row("最近一次诊断","查看并导出完整会话记录",R.drawable.ic_log,action={ model.diagnostics() })
            9 -> row("历史会话","查看此前的启动与退出记录",R.drawable.ic_log,action={ model.histories() })
            10 -> row("清理历史会话","删除已结束的会话记录和日志",R.drawable.ic_clean,action={
                dialog=ManagerDialogBuilder(this).setTitle("是否清理历史会话？")
                    .setMessage("将清理已结束的会话记录和日志，正在运行的会话会保留。")
                    .setNegativeButton("取消",null).setPositiveButton("清理") { _,_-> model.clearHistories() }.show()
            })
            11 -> row("采集输入卡顿","下一次启动采集一次，不记录输入文字",R.drawable.ic_bug_report,
                checked=model.sampleInput,changed={ model.sampleInput=it })
            13 -> row("权限管理","管理常用权限与悬浮窗授权",R.drawable.ic_shield,action={
                startActivity(Intent(this,PermissionsActivity::class.java))
            })
            14 -> row("关于喵盒","版本信息、错误报告与项目主页",R.drawable.ic_info,action={ showAbout() })
            15 -> row("兼容说明","查看当前框架能力与验证范围",R.drawable.ic_info,action={
                dialog=ManagerDialogBuilder(this).setTitle("兼容说明")
                    .setMessage("系统与模块兼容性以实际测试结果为准。模块回调完成不代表菜单已加载；多进程及全部模块能力尚未覆盖。")
                    .setPositiveButton("知道了",null).show()
            })
        }
    }
}
