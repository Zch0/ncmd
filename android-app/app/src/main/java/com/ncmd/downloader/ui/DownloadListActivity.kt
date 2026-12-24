package com.ncmd.downloader.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.ncmd.downloader.R
import com.ncmd.downloader.core.DownloadController
import com.ncmd.downloader.core.DownloadListStore
import com.ncmd.downloader.core.SettingsStore
import com.ncmd.downloader.databinding.ActivityDownloadListBinding
import com.ncmd.downloader.model.SongSummary
import kotlinx.coroutines.launch

/**
 * 统一下载列表页：搜索单曲与 URL 解析歌单共用。
 *
 * 条目持久化保存；可移出/清空/拖动排序；点击开始下载后由 DownloadController 创建
 * kind=list 的下载任务，完成（或部分完成）后自动移出成功条目。
 */
class DownloadListActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDownloadListBinding
    private lateinit var adapter: DownloadListAdapter
    private var pendingStartAction: (() -> Unit)? = null

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Snackbar.make(binding.root, "未授予通知权限，下载仍会继续，但无法显示进度通知", Snackbar.LENGTH_LONG).show()
        }
        pendingStartAction?.invoke()
        pendingStartAction = null
    }

    private val loginLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cookie = result.data?.getStringExtra(LoginWebActivity.EXTRA_COOKIE)
        if (!cookie.isNullOrBlank()) {
            lifecycleScope.launch {
                if (DownloadController.loginWithCookie(cookie)) {
                    startAfterChecks()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDownloadListBinding.inflate(layoutInflater)
        setContentView(binding.root)

        DownloadListStore.init(this)
        adapter = DownloadListAdapter { track -> removeTrack(track) }
        binding.rvList.layoutManager = LinearLayoutManager(this)
        binding.rvList.adapter = adapter

        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.UP or ItemTouchHelper.DOWN
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                adapter.move(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                DownloadListStore.reorder(adapter.currentItems.map { it.id })
            }

            override fun isLongPressDragEnabled(): Boolean = false
        })
        touchHelper.attachToRecyclerView(binding.rvList)
        adapter.onStartDrag = { holder -> touchHelper.startDrag(holder) }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item -> handleMenu(item.itemId) }
        binding.btnClear.setOnClickListener { confirmClear() }
        binding.btnStart.setOnClickListener { onStartClicked() }
        observeState()
    }

    private fun handleMenu(itemId: Int): Boolean = when (itemId) {
        R.id.action_url_download -> {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            finish()
            true
        }
        R.id.action_search -> {
            startActivity(Intent(this, SearchActivity::class.java)); true
        }
        R.id.action_download_list -> true
        R.id.action_log -> {
            startActivity(Intent(this, LogActivity::class.java)); true
        }
        R.id.action_settings -> {
            startActivity(Intent(this, SettingsActivity::class.java)); true
        }
        R.id.action_help -> {
            startActivity(Intent(this, HelpActivity::class.java)); true
        }
        else -> false
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadListStore.items.collect { list ->
                        adapter.submit(list)
                        render(list)
                        updateMenuCount(list.size)
                    }
                }
                launch {
                    DownloadController.messages.collect { msg ->
                        Snackbar.make(binding.root, msg, Snackbar.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun render(list: List<SongSummary>) {
        val count = list.size
        binding.tvSummary.text = getString(R.string.download_list_summary, count)
        binding.tvSummary.visibility = if (count > 0) View.VISIBLE else View.GONE
        binding.rvList.visibility = if (count > 0) View.VISIBLE else View.GONE
        binding.tvEmpty.visibility = if (count == 0) View.VISIBLE else View.GONE
        binding.btnClear.isEnabled = count > 0
        binding.btnStart.isEnabled = count > 0
        binding.btnStart.text = getString(R.string.download_list_start, count)
    }

    private fun updateMenuCount(count: Int) {
        val title = if (count > 0) {
            getString(R.string.menu_download_list) + "($count)"
        } else {
            getString(R.string.menu_download_list)
        }
        binding.toolbar.menu.findItem(R.id.action_download_list)?.title = title
    }

    private fun removeTrack(track: SongSummary) {
        if (DownloadListStore.remove(track.id)) {
            Snackbar.make(binding.root, R.string.download_list_removed, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun confirmClear() {
        val count = DownloadListStore.items.value.size
        if (count <= 0) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.download_list_clear_confirm_title)
            .setMessage(getString(R.string.download_list_clear_confirm_message, count))
            .setPositiveButton(R.string.download_list_clear) { _, _ ->
                DownloadListStore.clear()
                Snackbar.make(binding.root, R.string.download_list_cleared, Snackbar.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun onStartClicked() {
        if (DownloadListStore.items.value.isEmpty()) return
        val account = DownloadController.ui.value.account
        if (account?.loggedIn != true) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.download_list_not_login_title)
                .setMessage(R.string.download_list_not_login_message)
                .setPositiveButton(R.string.download_list_login) { _, _ ->
                    loginLauncher.launch(Intent(this, LoginWebActivity::class.java))
                }
                .setNeutralButton(R.string.download_list_continue) { _, _ -> startAfterChecks() }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        startAfterChecks()
    }

    private fun startAfterChecks() {
        if (DownloadListStore.items.value.isEmpty()) return
        if (SettingsStore.wifiOnly && !DownloadController.isOnWifi()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("当前不是 WiFi 网络")
                .setMessage("设置中开启了\"仅 WiFi 下载\"。是否仍然使用移动网络下载？")
                .setPositiveButton("继续下载") { _, _ -> requestNotificationThenStart() }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        requestNotificationThenStart()
    }

    private fun requestNotificationThenStart() {
        val needPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        val startAction: () -> Unit = { performStart() }
        if (needPermission) {
            pendingStartAction = startAction
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startAction()
        }
    }

    private fun performStart() {
        val entries = DownloadListStore.items.value.toList()
        if (entries.isEmpty()) return
        lifecycleScope.launch {
            if (DownloadController.startFromList(entries)) {
                Toast.makeText(this@DownloadListActivity, R.string.download_list_started, Toast.LENGTH_SHORT).show()
                startActivity(
                    Intent(this@DownloadListActivity, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                )
                finish()
            }
        }
    }
}
