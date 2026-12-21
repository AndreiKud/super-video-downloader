package com.myAllVideoBrowser.ui.main.home.browser

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.myAllVideoBrowser.ui.main.base.BaseViewModel
import com.myAllVideoBrowser.ui.main.home.browser.webTab.WebTab
import com.myAllVideoBrowser.util.SingleLiveEvent
import com.myAllVideoBrowser.ui.main.settings.SettingsViewModel
import javax.inject.Inject

class BrowserViewModel @Inject constructor() : BaseViewModel() {

    companion object {
        const val SEARCH_URL = "https://duckduckgo.com/?t=ffab&q=%s"

        var instance: BrowserViewModel? = null
    }

    var settingsModel: SettingsViewModel? = null

    val openPageEvent = SingleLiveEvent<WebTab>()

    val closePageEvent = SingleLiveEvent<WebTab>()

    val selectWebTabEvent = SingleLiveEvent<WebTab>()

    val updateWebTabEvent = SingleLiveEvent<WebTab>()

    private val _tabs = MutableLiveData(listOf(WebTab.HOME_TAB))
    val tabs: LiveData<List<WebTab>> = _tabs

    private val _currentTab = MutableLiveData(HOME_TAB_INDEX)
    val currentTab: LiveData<Int> = _currentTab

    fun setTabs(tabsList: List<WebTab>) {
        if (_tabs.value != tabsList) {
            _tabs.value = tabsList
        }
    }

    fun setCurrentTab(index: Int) {
        if (_currentTab.value != index) {
            _currentTab.value = index
        }
    }

    override fun start() {
        instance = this
    }

    override fun stop() {
        instance = null
    }
}
