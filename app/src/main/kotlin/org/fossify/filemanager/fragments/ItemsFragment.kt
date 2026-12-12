package org.fossify.filemanager.fragments

import android.annotation.SuppressLint
import android.content.Context
import android.os.Parcelable
import android.provider.MediaStore
import android.util.AttributeSet
import android.view.View
import android.webkit.MimeTypeMap
import androidx.recyclerview.widget.GridLayoutManager
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.StoragePickerDialog
import org.fossify.commons.extensions.*
import org.fossify.commons.helpers.*
import org.fossify.commons.models.FileDirItem
import org.fossify.commons.views.Breadcrumbs
import org.fossify.commons.views.MyGridLayoutManager
import org.fossify.commons.views.MyRecyclerView
import org.fossify.filemanager.R
import org.fossify.filemanager.activities.MainActivity
import org.fossify.filemanager.activities.SimpleActivity
import org.fossify.filemanager.adapters.ItemsAdapter
import org.fossify.filemanager.databinding.ItemsFragmentBinding
import org.fossify.filemanager.dialogs.CreateNewItemDialog
import org.fossify.filemanager.extensions.config
import org.fossify.filemanager.extensions.getAllVolumeNames
import org.fossify.filemanager.extensions.isPathInHiddenFolder
import org.fossify.filemanager.extensions.isPathOnRoot
import org.fossify.filemanager.helpers.MAX_COLUMN_COUNT
import org.fossify.filemanager.helpers.ARCHIVES
import org.fossify.filemanager.helpers.APKS
import org.fossify.filemanager.helpers.AUDIO
import org.fossify.filemanager.helpers.DOCUMENTS
import org.fossify.filemanager.helpers.IMAGES
import org.fossify.filemanager.helpers.OTHERS
import org.fossify.filemanager.helpers.RootHelpers
import org.fossify.filemanager.helpers.VIDEOS
import org.fossify.filemanager.helpers.archiveMimeTypes
import org.fossify.filemanager.helpers.extraAudioMimeTypes
import org.fossify.filemanager.helpers.extraDocumentMimeTypes
import org.fossify.filemanager.helpers.getListItemsFromFileDirItems
import org.fossify.filemanager.interfaces.ItemOperationsListener
import org.fossify.filemanager.models.ListItem
import java.io.File

class ItemsFragment(context: Context, attributeSet: AttributeSet) : MyViewPagerFragment<MyViewPagerFragment.ItemsInnerBinding>(context, attributeSet),
    ItemOperationsListener,
    Breadcrumbs.BreadcrumbsListener {
    private var showHidden = false
    private var lastSearchedText = ""
    private var scrollStates = HashMap<String, Parcelable>()
    private var zoomListener: MyRecyclerView.MyZoomListener? = null

    private var storedItems = ArrayList<ListItem>()
    private var itemsIgnoringSearch = ArrayList<ListItem>()
    private var selectedCategory: String? = null
    private var isShowingAllCategoryFiles = false
    private var isUpdatingCategoryChip = false
    private lateinit var binding: ItemsFragmentBinding

    override fun onFinishInflate() {
        super.onFinishInflate()
        binding = ItemsFragmentBinding.bind(this)
        innerBinding = ItemsInnerBinding(binding)
    }

    override fun setupFragment(activity: SimpleActivity) {
        if (this.activity == null) {
            this.activity = activity
            binding.apply {
                breadcrumbs.listener = this@ItemsFragment
                itemsSwipeRefresh.setOnRefreshListener { refreshFragment() }
                categoryChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
                    if (isUpdatingCategoryChip) {
                        return@setOnCheckedStateChangeListener
                    }

                    selectedCategory = when (checkedIds.firstOrNull()) {
                        R.id.filter_images -> IMAGES
                        R.id.filter_videos -> VIDEOS
                        R.id.filter_audio -> AUDIO
                        R.id.filter_documents -> DOCUMENTS
                        R.id.filter_archives -> ARCHIVES
                        R.id.filter_apks -> APKS
                        else -> null
                    }
                    updateCategoryHeader()
                    if (selectedCategory == null) {
                        isShowingAllCategoryFiles = false
                        binding.itemsPlaceholder.beGone()
                        openPath(currentPath, true)
                    } else if (isShowingAllCategoryFiles) {
                        loadDeviceCategoryFiles()
                    } else {
                        addItems(itemsIgnoringSearch, true)
                    }
                }
                categoryFilterBack.setOnClickListener { clearCategoryFilter() }
                itemsFab.setOnClickListener {
                    if (isCreateDocumentIntent) {
                        (activity as MainActivity).createDocumentConfirmed(currentPath)
                    } else {
                        createNewItem()
                    }
                }
            }
        }
    }

    override fun onResume(textColor: Int) {
        context!!.updateTextColors(this)
        getRecyclerAdapter()?.apply {
            updatePrimaryColor()
            updateTextColor(textColor)
            initDrawables()
        }

        binding.apply {
            val properPrimaryColor = context!!.getProperPrimaryColor()
            itemsFastscroller.updateColors(properPrimaryColor)
            progressBar.setIndicatorColor(properPrimaryColor)
            progressBar.trackColor = properPrimaryColor.adjustAlpha(LOWER_ALPHA)

            if (currentPath != "") {
                breadcrumbs.updateColor(textColor)
            }

            itemsSwipeRefresh.isEnabled = lastSearchedText.isEmpty() && activity?.config?.enablePullToRefresh != false
        }
    }

    override fun setupFontSize() {
        getRecyclerAdapter()?.updateFontSizes()
        if (currentPath != "") {
            binding.breadcrumbs.updateFontSize(context!!.getTextSize(), false)
        }
    }

    override fun setupDateTimeFormat() {
        getRecyclerAdapter()?.updateDateTimeFormat()
    }

    override fun finishActMode() {
        getRecyclerAdapter()?.finishActMode()
    }

    fun openPath(path: String, forceRefresh: Boolean = false) {
        if ((activity as? BaseSimpleActivity)?.isAskingPermissions == true) {
            return
        }

        var realPath = path.trimEnd('/')
        if (realPath.isEmpty()) {
            realPath = "/"
        }

        scrollStates[currentPath] = getScrollState()!!
        currentPath = realPath
        showHidden = context!!.config.shouldShowHidden()
        if (isShowingAllCategoryFiles && selectedCategory != null) {
            binding.breadcrumbs.setBreadcrumb(currentPath)
            showProgressBar()
            loadDeviceCategoryFiles()
            return
        }
        showProgressBar()
        getItems(currentPath) { originalPath, listItems ->
            if (currentPath != originalPath) {
                return@getItems
            }

            FileDirItem.sorting = context!!.config.getFolderSorting(currentPath)
            listItems.sort()

            if (context!!.config.getFolderViewType(currentPath) == VIEW_TYPE_GRID && listItems.none { it.isSectionTitle }) {
                if (listItems.any { it.mIsDirectory } && listItems.any { !it.mIsDirectory }) {
                    val firstFileIndex = listItems.indexOfFirst { !it.mIsDirectory }
                    if (firstFileIndex != -1) {
                        val sectionTitle = ListItem("", "", false, 0, 0, 0, false, true)
                        listItems.add(firstFileIndex, sectionTitle)
                    }
                }
            }

            itemsIgnoringSearch = listItems
            activity?.runOnUiThread {
                (activity as? MainActivity)?.refreshMenuItems()
                addItems(listItems, forceRefresh)
                if (context != null && currentViewType != context!!.config.getFolderViewType(currentPath)) {
                    setupLayoutManager()
                }
                hideProgressBar()
            }
        }
    }

    private fun addItems(items: ArrayList<ListItem>, forceRefresh: Boolean = false) {
        activity?.runOnUiThread {
            binding.itemsSwipeRefresh.isRefreshing = false
            binding.breadcrumbs.setBreadcrumb(currentPath)
            val visibleItems = getItemsForSelectedCategory(items)
            if (!forceRefresh && visibleItems.hashCode() == storedItems.hashCode()) {
                return@runOnUiThread
            }

            storedItems = visibleItems
            if (binding.itemsList.adapter == null) {
                binding.breadcrumbs.updateFontSize(context!!.getTextSize(), true)
            }

            ItemsAdapter(activity as SimpleActivity, storedItems, this, binding.itemsList, isPickMultipleIntent, binding.itemsSwipeRefresh) {
                if ((it as? ListItem)?.isSectionTitle == true) {
                    openDirectory(it.mPath)
                    searchClosed()
                } else {
                    itemClicked(it as FileDirItem)
                }
            }.apply {
                setupZoomListener(zoomListener)
                binding.itemsList.adapter = this
            }

            if (context.areSystemAnimationsEnabled) {
                binding.itemsList.scheduleLayoutAnimation()
            }

            getRecyclerLayoutManager().onRestoreInstanceState(scrollStates[currentPath])
        }
    }

    fun setCategoryFilter(category: String, showAllDeviceFiles: Boolean = false, path: String? = null) {
        selectedCategory = category
        isShowingAllCategoryFiles = showAllDeviceFiles
        isUpdatingCategoryChip = true
        val chipId = getCategoryChipId(category)
        if (chipId == View.NO_ID) {
            binding.categoryChipGroup.clearCheck()
        } else {
            binding.categoryChipGroup.check(chipId)
        }
        isUpdatingCategoryChip = false
        updateCategoryHeader()

        if (path != null) {
            openPath(path, true)
        } else if (isShowingAllCategoryFiles) {
            if (currentPath.isNotEmpty()) {
                loadDeviceCategoryFiles()
            }
        } else {
            addItems(itemsIgnoringSearch, true)
        }
    }

    fun clearCategoryFilter(): Boolean {
        if (selectedCategory == null) {
            return false
        }

        selectedCategory = null
        isShowingAllCategoryFiles = false
        binding.itemsPlaceholder.beGone()
        isUpdatingCategoryChip = true
        binding.categoryChipGroup.clearCheck()
        isUpdatingCategoryChip = false
        updateCategoryHeader()
        openPath(currentPath, true)
        return true
    }

    private fun getCategoryChipId(category: String) = when (category) {
        IMAGES -> R.id.filter_images
        VIDEOS -> R.id.filter_videos
        AUDIO -> R.id.filter_audio
        DOCUMENTS -> R.id.filter_documents
        ARCHIVES -> R.id.filter_archives
        APKS -> R.id.filter_apks
        else -> View.NO_ID
    }

    private fun updateCategoryHeader() {
        val category = selectedCategory
        binding.categoryFilterHeader.visibility = if (category == null) View.GONE else View.VISIBLE
        if (category == null) {
            return
        }

        val titleResource = when (category) {
            IMAGES -> R.string.images
            VIDEOS -> R.string.videos
            AUDIO -> R.string.audio
            DOCUMENTS -> R.string.documents
            ARCHIVES -> R.string.archives
            APKS -> R.string.apks
            OTHERS -> R.string.others
            else -> R.string.files_tab
        }
        val currentContext = context ?: return
        binding.categoryFilterTitle.text =
            currentContext.getString(R.string.category_filter_header, currentContext.getString(titleResource))
    }

    @SuppressLint("NewApi")
    private fun loadDeviceCategoryFiles() {
        val category = selectedCategory ?: return
        val currentActivity = activity ?: return
        val currentContext = context ?: return
        val showHiddenFiles = showHidden
        showProgressBar()

        ensureBackgroundThread {
            val fileDirItems = ArrayList<FileDirItem>()
            val projection = arrayOf(
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED
            )

            currentContext.getAllVolumeNames().forEach { volumeName ->
                try {
                    currentContext.queryCursor(MediaStore.Files.getContentUri(volumeName), projection) { cursor ->
                        val name = cursor.getStringValue(MediaStore.Files.FileColumns.DISPLAY_NAME).orEmpty()
                        val path = cursor.getStringValue(MediaStore.Files.FileColumns.DATA).orEmpty()
                        val mimeType = cursor.getStringValue(MediaStore.Files.FileColumns.MIME_TYPE)
                        if (
                            name.isEmpty() ||
                            path.isEmpty() ||
                            (!showHiddenFiles && (name.startsWith('.') || path.isPathInHiddenFolder())) ||
                            !matchesCategory(category, name, mimeType)
                        ) {
                            return@queryCursor
                        }

                        val size = cursor.getLongValue(MediaStore.Files.FileColumns.SIZE)
                        if (size <= 0L) {
                            return@queryCursor
                        }

                        val modified = cursor.getLongValue(MediaStore.Files.FileColumns.DATE_MODIFIED) * 1000
                        fileDirItems.add(FileDirItem(path, name, false, 0, size, modified))
                    }
                } catch (exception: Exception) {
                    currentActivity.showErrorToast(exception)
                }
            }

            FileDirItem.sorting = currentContext.config.getFolderSorting(category)
            val listItems = getListItemsFromFileDirItems(fileDirItems)
            listItems.sort()
            currentActivity.runOnUiThread {
                if (!isShowingAllCategoryFiles || selectedCategory != category) {
                    return@runOnUiThread
                }
                itemsIgnoringSearch = listItems
                addItems(listItems, true)
                binding.itemsPlaceholder.beVisibleIf(listItems.isEmpty())
                hideProgressBar()
            }
        }
    }

    private fun getItemsForSelectedCategory(items: ArrayList<ListItem>): ArrayList<ListItem> {
        val category = selectedCategory ?: return items
        return items.filter { item ->
            if (item.isSectionTitle || item.isGridTypeDivider) {
                false
            } else if (item.isDirectory) {
                true
            } else {
                matchesCategory(category, item.mName)
            }
        }.toCollection(ArrayList())
    }

    private fun matchesCategory(category: String, name: String, providedMimeType: String? = null): Boolean {
        val extension = name.substringAfterLast('.', "").lowercase()
        val mimeType = providedMimeType?.lowercase()
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)?.lowercase()
        return when (category) {
            IMAGES -> mimeType?.startsWith("image/") == true || extension in IMAGE_EXTENSIONS
            VIDEOS -> mimeType?.startsWith("video/") == true || extension in VIDEO_EXTENSIONS
            AUDIO -> mimeType?.startsWith("audio/") == true ||
                mimeType != null && mimeType in extraAudioMimeTypes ||
                extension in AUDIO_EXTENSIONS
            DOCUMENTS -> extension in DOCUMENT_EXTENSIONS ||
                mimeType?.startsWith("text/") == true ||
                mimeType != null && mimeType in extraDocumentMimeTypes
            ARCHIVES -> extension in ARCHIVE_EXTENSIONS || mimeType != null && mimeType in archiveMimeTypes
            APKS -> extension in APK_EXTENSIONS || mimeType == "application/vnd.android.package-archive"
            OTHERS -> !matchesKnownCategory(extension, mimeType)
            else -> false
        }
    }

    private fun matchesKnownCategory(extension: String, mimeType: String?) =
        mimeType?.startsWith("image/") == true ||
            mimeType?.startsWith("video/") == true ||
            mimeType?.startsWith("audio/") == true ||
            mimeType?.startsWith("text/") == true ||
            mimeType != null && (
                mimeType in extraAudioMimeTypes ||
                    mimeType in extraDocumentMimeTypes ||
                    mimeType in archiveMimeTypes ||
                    mimeType == "application/vnd.android.package-archive"
                ) ||
            extension in IMAGE_EXTENSIONS ||
            extension in VIDEO_EXTENSIONS ||
            extension in AUDIO_EXTENSIONS ||
            extension in DOCUMENT_EXTENSIONS ||
            extension in ARCHIVE_EXTENSIONS ||
            extension in APK_EXTENSIONS

    private companion object {
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "svg")
        val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v")
        val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "ogg", "wav", "flac", "wma", "opus")
        val DOCUMENT_EXTENSIONS = setOf("doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp", "rtf", "csv")
        val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz")
        val APK_EXTENSIONS = setOf("apk", "apks", "xapk", "apkm")
    }

    private fun getScrollState() = getRecyclerLayoutManager().onSaveInstanceState()

    private fun getRecyclerLayoutManager() = (binding.itemsList.layoutManager as MyGridLayoutManager)

    @SuppressLint("NewApi")
    private fun getItems(path: String, callback: (originalPath: String, items: ArrayList<ListItem>) -> Unit) {
        ensureBackgroundThread {
            if (activity?.isDestroyed == false && activity?.isFinishing == false) {
                val config = context!!.config
                if (context.isRestrictedSAFOnlyRoot(path)) {
                    activity?.runOnUiThread { hideProgressBar() }
                    activity?.handleAndroidSAFDialog(path, openInSystemAppAllowed = true) {
                        if (!it) {
                            activity?.toast(R.string.no_storage_permissions)
                            return@handleAndroidSAFDialog
                        }
                        val getProperChildCount = context!!.config.getFolderViewType(currentPath) == VIEW_TYPE_LIST
                        context.getAndroidSAFFileItems(path, context.config.shouldShowHidden(), getProperChildCount) { fileItems ->
                            callback(path, getListItemsFromFileDirItems(fileItems))
                        }
                    }
                } else if (context!!.isPathOnOTG(path) && config.OTGTreeUri.isNotEmpty()) {
                    val getProperFileSize = context!!.config.getFolderSorting(currentPath) and SORT_BY_SIZE != 0
                    context!!.getOTGItems(path, config.shouldShowHidden(), getProperFileSize) {
                        callback(path, getListItemsFromFileDirItems(it))
                    }
                } else if (!config.enableRootAccess || !context!!.isPathOnRoot(path)) {
                    getRegularItemsOf(path, callback)
                } else {
                    RootHelpers(activity!!).getFiles(path, callback)
                }
            }
        }
    }

    private fun getRegularItemsOf(path: String, callback: (originalPath: String, items: ArrayList<ListItem>) -> Unit) {
        val items = ArrayList<ListItem>()
        val files = File(path).listFiles()?.filterNotNull()
        if (context == null || files == null) {
            callback(path, items)
            return
        }

        val isSortingBySize = context!!.config.getFolderSorting(currentPath) and SORT_BY_SIZE != 0
        val getProperChildCount = context!!.config.getFolderViewType(currentPath) == VIEW_TYPE_LIST
        val lastModifieds = context!!.getFolderLastModifieds(path)

        for (file in files) {
            val listItem = getListItemFromFile(file, isSortingBySize, lastModifieds, false)
            if (listItem != null) {
                if (wantedMimeTypes.any { isProperMimeType(it, file.absolutePath, file.isDirectory) }) {
                    items.add(listItem)
                }
            }
        }

        // send out the initial item list asap, get proper child count asynchronously as it can be slow
        callback(path, items)

        if (getProperChildCount) {
            items.filter { it.mIsDirectory }.forEach {
                if (context != null) {
                    val childrenCount = it.getDirectChildrenCount(activity as BaseSimpleActivity, showHidden)
                    if (childrenCount != 0) {
                        activity?.runOnUiThread {
                            getRecyclerAdapter()?.updateChildCount(it.mPath, childrenCount)
                        }
                    }
                }
            }
        }
    }

    private fun getListItemFromFile(file: File, isSortingBySize: Boolean, lastModifieds: HashMap<String, Long>, getProperChildCount: Boolean): ListItem? {
        val curPath = file.absolutePath
        val curName = file.name
        if (!showHidden && curName.startsWith(".")) {
            return null
        }

        var lastModified = lastModifieds.remove(curPath)
        val isDirectory = file.isDirectory
        val children = if (isDirectory && getProperChildCount) file.getDirectChildrenCount(context, showHidden) else 0
        val size = if (isDirectory) {
            if (isSortingBySize) {
                file.getProperSize(showHidden)
            } else {
                0L
            }
        } else {
            file.length()
        }

        if (lastModified == null) {
            lastModified = file.lastModified()
        }

        return ListItem(curPath, curName, isDirectory, children, size, lastModified, false, false)
    }

    private fun getListItemsFromFileDirItems(fileDirItems: ArrayList<FileDirItem>): ArrayList<ListItem> {
        val listItems = ArrayList<ListItem>()
        fileDirItems.forEach {
            val listItem = ListItem(it.path, it.name, it.isDirectory, it.children, it.size, it.modified, false, false)
            if (wantedMimeTypes.any { mimeType -> isProperMimeType(mimeType, it.path, it.isDirectory) }) {
                listItems.add(listItem)
            }
        }
        return listItems
    }

    private fun itemClicked(item: FileDirItem) {
        if (item.isDirectory) {
            openDirectory(item.path)
        } else {
            clickedPath(item.path)
        }
    }

    private fun openDirectory(path: String) {
        (activity as? MainActivity)?.apply {
            openedDirectory()
        }
        openPath(path)
    }

    override fun searchQueryChanged(text: String) {
        lastSearchedText = text
        if (context == null) {
            return
        }

        binding.apply {
            itemsSwipeRefresh.isEnabled = text.isEmpty() && activity?.config?.enablePullToRefresh != false
            when {
                text.isEmpty() -> {
                    itemsFastscroller.beVisible()
                    getRecyclerAdapter()?.updateItems(itemsIgnoringSearch)
                    itemsPlaceholder.beGone()
                    itemsPlaceholder2.beGone()
                    hideProgressBar()
                }

                text.length == 1 -> {
                    itemsFastscroller.beGone()
                    itemsPlaceholder.beVisible()
                    itemsPlaceholder2.beVisible()
                    hideProgressBar()
                }

                else -> {
                    showProgressBar()
                    ensureBackgroundThread {
                        val files = searchFiles(text, currentPath)
                        files.sortBy { it.getParentPath() }

                        if (lastSearchedText != text) {
                            return@ensureBackgroundThread
                        }

                        val listItems = ArrayList<ListItem>()

                        var previousParent = ""
                        files.forEach {
                            val parent = it.mPath.getParentPath()
                            if (!it.isDirectory && parent != previousParent && context != null) {
                                val sectionTitle = ListItem(parent, context!!.humanizePath(parent), false, 0, 0, 0, true, false)
                                listItems.add(sectionTitle)
                                previousParent = parent
                            }

                            if (it.isDirectory) {
                                val sectionTitle = ListItem(it.path, context!!.humanizePath(it.path), true, 0, 0, 0, true, false)
                                listItems.add(sectionTitle)
                                previousParent = parent
                            }

                            if (!it.isDirectory) {
                                listItems.add(it)
                            }
                        }

                        activity?.runOnUiThread {
                            getRecyclerAdapter()?.updateItems(listItems, text)
                            itemsFastscroller.beVisibleIf(listItems.isNotEmpty())
                            itemsPlaceholder.beVisibleIf(listItems.isEmpty())
                            itemsPlaceholder2.beGone()
                            hideProgressBar()
                        }
                    }
                }
            }
        }
    }

    private fun searchFiles(text: String, path: String): ArrayList<ListItem> {
        val files = ArrayList<ListItem>()
        if (context == null) {
            return files
        }

        val normalizedText = text.normalizeString()
        val sorting = context!!.config.getFolderSorting(path)
        FileDirItem.sorting = context!!.config.getFolderSorting(currentPath)
        val isSortingBySize = sorting and SORT_BY_SIZE != 0
        File(path).listFiles()?.sortedBy { it.isDirectory }?.forEach {
            if (!showHidden && it.isHidden) {
                return@forEach
            }

            if (it.isDirectory) {
                if (it.name.normalizeString().contains(normalizedText, true)) {
                    val fileDirItem = getListItemFromFile(it, isSortingBySize, HashMap(), false)
                    if (fileDirItem != null) {
                        files.add(fileDirItem)
                    }
                }

                files.addAll(searchFiles(text, it.absolutePath))
            } else {
                if (it.name.normalizeString().contains(normalizedText, true)) {
                    val fileDirItem = getListItemFromFile(it, isSortingBySize, HashMap(), false)
                    if (fileDirItem != null) {
                        files.add(fileDirItem)
                    }
                }
            }
        }
        return files
    }

    private fun searchClosed() {
        binding.apply {
            lastSearchedText = ""
            itemsSwipeRefresh.isEnabled = activity?.config?.enablePullToRefresh != false
            itemsFastscroller.beVisible()
            itemsPlaceholder.beGone()
            itemsPlaceholder2.beGone()
            hideProgressBar()
        }
    }

    private fun createNewItem() {
        CreateNewItemDialog(activity as SimpleActivity, currentPath) {
            if (it) {
                refreshFragment()
            } else {
                activity?.toast(R.string.unknown_error_occurred)
            }
        }
    }

    private fun getRecyclerAdapter() = binding.itemsList.adapter as? ItemsAdapter

    private fun setupLayoutManager() {
        if (context!!.config.getFolderViewType(currentPath) == VIEW_TYPE_GRID) {
            currentViewType = VIEW_TYPE_GRID
            setupGridLayoutManager()
        } else {
            currentViewType = VIEW_TYPE_LIST
            setupListLayoutManager()
        }

        binding.itemsList.adapter = null
        initZoomListener()
        addItems(storedItems, true)
    }

    private fun setupGridLayoutManager() {
        val layoutManager = binding.itemsList.layoutManager as MyGridLayoutManager
        layoutManager.spanCount = context?.config?.fileColumnCnt ?: 3

        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (getRecyclerAdapter()?.isASectionTitle(position) == true || getRecyclerAdapter()?.isGridTypeDivider(position) == true) {
                    layoutManager.spanCount
                } else {
                    1
                }
            }
        }
    }

    private fun setupListLayoutManager() {
        val layoutManager = binding.itemsList.layoutManager as MyGridLayoutManager
        layoutManager.spanCount = 1
        zoomListener = null
    }

    private fun initZoomListener() {
        if (context?.config?.getFolderViewType(currentPath) == VIEW_TYPE_GRID) {
            val layoutManager = binding.itemsList.layoutManager as MyGridLayoutManager
            zoomListener = object : MyRecyclerView.MyZoomListener {
                override fun zoomIn() {
                    if (layoutManager.spanCount > 1) {
                        reduceColumnCount()
                        getRecyclerAdapter()?.finishActMode()
                    }
                }

                override fun zoomOut() {
                    if (layoutManager.spanCount < MAX_COLUMN_COUNT) {
                        increaseColumnCount()
                        getRecyclerAdapter()?.finishActMode()
                    }
                }
            }
        } else {
            zoomListener = null
        }
    }

    private fun increaseColumnCount() {
        if (currentViewType == VIEW_TYPE_GRID) {
            context!!.config.fileColumnCnt += 1
            (activity as? MainActivity)?.updateFragmentColumnCounts()
        }
    }

    private fun reduceColumnCount() {
        if (currentViewType == VIEW_TYPE_GRID) {
            context!!.config.fileColumnCnt -= 1
            (activity as? MainActivity)?.updateFragmentColumnCounts()
        }
    }

    override fun columnCountChanged() {
        (binding.itemsList.layoutManager as MyGridLayoutManager).spanCount = context!!.config.fileColumnCnt
        (activity as? MainActivity)?.refreshMenuItems()
        getRecyclerAdapter()?.apply {
            notifyItemRangeChanged(0, listItems.size)
        }
    }

    fun showProgressBar() {
        binding.progressBar.show()
    }

    private fun hideProgressBar() {
        binding.progressBar.hide()
    }

    fun getBreadcrumbs() = binding.breadcrumbs

    override fun toggleFilenameVisibility() {
        getRecyclerAdapter()?.updateDisplayFilenamesInGrid()
    }

    override fun breadcrumbClicked(id: Int) {
        if (id == 0) {
            StoragePickerDialog(activity as SimpleActivity, currentPath, context!!.config.enableRootAccess, true) {
                getRecyclerAdapter()?.finishActMode()
                openPath(it)
            }
        } else {
            val item = binding.breadcrumbs.getItem(id)
            openPath(item.path)
        }
    }

    override fun refreshFragment() {
        openPath(currentPath)
    }

    override fun deleteFiles(files: ArrayList<FileDirItem>) {
        val hasFolder = files.any { it.isDirectory }
        handleFileDeleting(files, hasFolder)
    }

    override fun selectedPaths(paths: ArrayList<String>) {
        (activity as MainActivity).pickedPaths(paths)
    }
}
