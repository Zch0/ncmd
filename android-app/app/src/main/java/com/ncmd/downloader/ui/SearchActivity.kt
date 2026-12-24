package com.ncmd.downloader.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import com.ncmd.downloader.R
import com.ncmd.downloader.core.DownloadController
import com.ncmd.downloader.core.DownloadListStore
import com.ncmd.downloader.core.Ui
import com.ncmd.downloader.databinding.ActivitySearchBinding
import com.ncmd.downloader.model.PlayUrlInfo
import com.ncmd.downloader.model.SongSummary
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 应用内搜索歌曲 + 试听 + 加入统一下载列表。
 */
class SearchActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySearchBinding
    private lateinit var adapter: SearchAdapter
    private lateinit var player: PreviewPlayer

    private val results = mutableListOf<SongSummary>()
    private var keyword = ""
    private var total = 0
    private var hasMore = false
    private var loading = false
    private var searchSeq = 0

    private var activeTrack: SongSummary? = null
    private var playInfo: PlayUrlInfo? = null
    private var loadingTrackId: Long? = null
    private var playJob: Job? = null
    private var playRequestSeq = 0
    private var userSeeking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = SearchAdapter(
            onPlayClick = { track -> onPlayClicked(track) },
            onAddChanged = { track, checked -> onAddChanged(track, checked) },
        )
        binding.rvResults.layoutManager = LinearLayoutManager(this)
        binding.rvResults.adapter = adapter
        binding.rvResults.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || loading || !hasMore) return
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val lastVisible = lm.findLastVisibleItemPosition()
                if (lastVisible >= adapter.itemCount - 4) {
                    startSearch(reset = false)
                }
            }
        })

        player = PreviewPlayer(this)
        player.listener = object : PreviewPlayer.Listener {
            override fun onPlayingChanged(trackId: Long?, playing: Boolean) {
                if (trackId == null) {
                    adapter.setPlaybackState(null, null, null)
                    binding.btnPlayerToggle.setImageResource(R.drawable.ic_play)
                    binding.btnPlayerToggle.isEnabled = false
                    return
                }
                adapter.setPlaybackState(
                    activeId = trackId,
                    playingId = if (playing) trackId else null,
                    loadingId = loadingTrackId,
                )
                binding.btnPlayerToggle.setImageResource(
                    if (playing) R.drawable.ic_pause else R.drawable.ic_play
                )
                binding.btnPlayerToggle.isEnabled = player.isPrepared
            }

            override fun onPrepared(trackId: Long, durationMs: Int) {
                loadingTrackId = null
                activeTrack?.let { track ->
                    if (track.id == trackId) updatePlayerSubtitle(track, playInfo, loading = false)
                }
                adapter.setPlaybackState(trackId, trackId, null)
                binding.btnPlayerToggle.isEnabled = true
                binding.btnPlayerToggle.setImageResource(R.drawable.ic_pause)
                binding.seekPlayer.isEnabled = durationMs > 0
                if (durationMs > 0) {
                    binding.tvPlayerDur.text = formatTime(durationMs.toLong())
                }
                updatePlaybackProgress()
            }

            override fun onCompletion(trackId: Long) {
                binding.seekPlayer.progress = 0
                binding.tvPlayerPos.text = formatTime(0)
                adapter.setPlaybackState(trackId, null, null)
            }

            override fun onError(trackId: Long?, message: String) {
                loadingTrackId = null
                activeTrack = null
                playInfo = null
                adapter.setPlaybackState(null, null, null)
                binding.cardPlayer.visibility = View.GONE
                binding.btnPlayerToggle.isEnabled = false
                Snackbar.make(
                    binding.root,
                    getString(R.string.search_play_failed, message),
                    Snackbar.LENGTH_LONG,
                ).show()
            }
        }

        setupToolbar()
        setupSearch()
        setupPlayerControls()
        observeState()
    }

    override fun onDestroy() {
        playJob?.cancel()
        player.listener = null
        player.release()
        super.onDestroy()
    }

    private fun setupToolbar() {
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item -> handleMenu(item.itemId) }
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
            binding.etSearch.requestFocus()
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(binding.etSearch, InputMethodManager.SHOW_IMPLICIT)
            true
        }
        R.id.action_download_list -> {
            startActivity(Intent(this, DownloadListActivity::class.java))
            true
        }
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

    private fun setupSearch() {
        binding.etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO
            ) {
                startSearch(reset = true)
                true
            } else {
                false
            }
        }
    }

    private fun setupPlayerControls() {
        binding.seekPlayer.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || !player.isPrepared) return
                val duration = player.totalDuration
                if (duration > 0) {
                    val ms = progress.toLong() * duration / 1000L
                    binding.tvPlayerPos.text = formatTime(ms)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                val progress = seekBar?.progress ?: return
                val duration = player.totalDuration
                if (player.isPrepared && duration > 0) {
                    player.seekTo(progress.toLong() * duration / 1000L)
                }
            }
        })

        binding.btnPlayerToggle.setOnClickListener {
            if (player.isPrepared) player.toggle()
        }
        binding.btnPlayerClose.setOnClickListener { closePlayer() }
    }

    private fun closePlayer() {
        playRequestSeq++
        playJob?.cancel()
        loadingTrackId = null
        activeTrack = null
        playInfo = null
        player.release()
        adapter.setPlaybackState(null, null, null)
        binding.cardPlayer.visibility = View.GONE
        binding.btnPlayerToggle.isEnabled = false
        binding.seekPlayer.progress = 0
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    DownloadListStore.items.collect { list ->
                        val ids = list.mapTo(HashSet()) { it.id }
                        adapter.setSelectedIds(ids)
                        updateMenuCount(list.size)
                    }
                }
                launch {
                    while (isActive) {
                        updatePlaybackProgress()
                        delay(250)
                    }
                }
            }
        }
    }

    private fun updateMenuCount(count: Int) {
        val title = if (count > 0) {
            getString(R.string.menu_download_list) + "($count)"
        } else {
            getString(R.string.menu_download_list)
        }
        binding.toolbar.menu.findItem(R.id.action_download_list)?.title = title
    }

    private fun updatePlaybackProgress() {
        if (binding.cardPlayer.visibility != View.VISIBLE) return
        if (!player.isPrepared) return
        val duration = player.totalDuration
        if (duration <= 0) return
        binding.tvPlayerDur.text = formatTime(duration.toLong())
        if (userSeeking) return
        val position = player.currentPosition.coerceIn(0, duration)
        binding.seekPlayer.progress = ((position.toLong() * 1000L) / duration).toInt()
        binding.tvPlayerPos.text = formatTime(position.toLong())
    }

    private fun startSearch(reset: Boolean) {
        if (loading) return
        val input = binding.etSearch.text?.toString()?.trim().orEmpty()
        if (input.isEmpty()) {
            Snackbar.make(binding.root, R.string.search_empty, Snackbar.LENGTH_SHORT).show()
            return
        }
        if (!reset && input != keyword) return
        if (reset) {
            keyword = input
            searchSeq++
            hideKeyboard()
            binding.etSearch.clearFocus()
        }
        val seq = searchSeq
        val offset = if (reset) 0 else results.size
        loading = true
        binding.progressSearch.visibility = View.VISIBLE
        binding.tvStatus.setText(R.string.search_loading)
        if (reset) {
            results.clear()
            adapter.submitList(emptyList())
            total = 0
            hasMore = false
        }
        lifecycleScope.launch {
            try {
                val result = DownloadController.search(keyword, 30, offset)
                if (seq != searchSeq) return@launch
                val seen = results.mapTo(HashSet()) { it.id }
                var appended = 0
                result.tracks.forEach { track ->
                    if (seen.add(track.id)) {
                        results.add(track)
                        appended++
                    }
                }
                total = if (result.total > 0) result.total else results.size
                hasMore = result.hasMore && appended > 0
                adapter.submitList(results.toList())
                if (results.isEmpty()) {
                    binding.tvStatus.setText(R.string.search_no_result)
                } else {
                    val count = maxOf(total, results.size)
                    binding.tvStatus.text = if (hasMore) {
                        getString(R.string.search_result_count, count)
                    } else {
                        getString(R.string.search_result_count_end, count)
                    }
                }
            } catch (t: Throwable) {
                if (seq != searchSeq) return@launch
                val message = getString(R.string.search_failed, t.message ?: getString(R.string.unknown))
                if (results.isEmpty()) binding.tvStatus.text = message
                Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
            } finally {
                if (seq == searchSeq) {
                    loading = false
                    binding.progressSearch.visibility = View.GONE
                }
            }
        }
    }

    private fun onAddChanged(track: SongSummary, checked: Boolean) {
        val changed = if (checked) {
            DownloadListStore.add(track)
        } else {
            DownloadListStore.remove(track.id)
        }
        adapter.setSelectedIds(DownloadListStore.items.value.mapTo(HashSet()) { it.id })
        if (changed) {
            Snackbar.make(
                binding.root,
                if (checked) R.string.search_added else R.string.search_removed,
                Snackbar.LENGTH_SHORT,
            ).show()
        }
    }

    private fun onPlayClicked(track: SongSummary) {
        if (player.activeTrackId == track.id && player.isPrepared) {
            player.toggle()
            return
        }
        if (loadingTrackId == track.id) return

        playJob?.cancel()
        playRequestSeq++
        val requestId = playRequestSeq
        player.release()
        loadingTrackId = track.id
        activeTrack = track
        playInfo = null
        adapter.setPlaybackState(track.id, null, track.id)
        showPlayerLoading(track)

        playJob = lifecycleScope.launch {
            try {
                val info = DownloadController.playUrl(track.id)
                if (requestId != playRequestSeq) return@launch
                playInfo = info
                // 保持 loading 提示，直到 MediaPlayer 准备完成
                updatePlayerSubtitle(track, info, loading = true)
                player.prepare(track.id, info.url)
            } catch (t: Throwable) {
                if (requestId != playRequestSeq) return@launch
                loadingTrackId = null
                activeTrack = null
                playInfo = null
                adapter.setPlaybackState(null, null, null)
                binding.cardPlayer.visibility = View.GONE
                binding.btnPlayerToggle.isEnabled = false
                Snackbar.make(
                    binding.root,
                    getString(R.string.search_play_failed, t.message ?: getString(R.string.unknown)),
                    Snackbar.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun showPlayerLoading(track: SongSummary) {
        binding.cardPlayer.visibility = View.VISIBLE
        binding.tvPlayerTitle.text = track.title
        updatePlayerSubtitle(track, null, loading = true)
        binding.seekPlayer.progress = 0
        binding.seekPlayer.isEnabled = false
        binding.tvPlayerPos.text = "0:00"
        binding.tvPlayerDur.text = if (track.durationMs > 0) {
            Ui.formatDuration(track.durationMs)
        } else {
            "0:00"
        }
        binding.btnPlayerToggle.setImageResource(R.drawable.ic_play)
        binding.btnPlayerToggle.isEnabled = false
    }

    private fun updatePlayerSubtitle(track: SongSummary, info: PlayUrlInfo?, loading: Boolean) {
        val parts = buildList {
            if (track.artists.isNotBlank()) add(track.artists)
            if (loading) {
                add(getString(R.string.search_play_loading))
            } else if (info?.trial == true) {
                add(getString(R.string.search_trial))
            }
        }
        binding.tvPlayerSub.text = parts.joinToString(" · ")
    }

    private fun formatTime(ms: Long): String = if (ms <= 0) "0:00" else Ui.formatDuration(ms)

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }
}
