/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.music.playback

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.offline.Download
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.metrolist.innertube.YouTube
import com.metrolist.innertube.models.AlbumItem
import com.metrolist.innertube.models.ArtistItem
import com.metrolist.innertube.models.PlaylistItem
import com.metrolist.innertube.models.SongItem
import com.metrolist.innertube.models.filterExplicit
import com.metrolist.innertube.models.filterVideoSongs
import com.metrolist.innertube.pages.HomePage
import com.metrolist.innertube.utils.completed
import com.metrolist.music.R
import com.metrolist.music.constants.AndroidAutoSectionsOrderKey
import com.metrolist.music.constants.AndroidAutoYouTubePlaylistsKey
import com.metrolist.music.constants.HideExplicitKey
import com.metrolist.music.constants.HideVideoSongsKey
import com.metrolist.music.constants.InnerTubeCookieKey
import com.metrolist.music.constants.MediaSessionConstants
import com.metrolist.music.db.MusicDatabase
import com.metrolist.music.db.entities.PlaylistEntity
import com.metrolist.music.db.entities.Song
import com.metrolist.music.extensions.toMediaItem
import com.metrolist.music.extensions.toggleRepeatMode
import com.metrolist.music.models.toMediaMetadata
import com.metrolist.music.ui.screens.settings.AndroidAutoSection
import com.metrolist.music.ui.screens.settings.serializeSections
import com.metrolist.music.utils.dataStore
import com.metrolist.music.utils.get
import com.metrolist.music.utils.getArtistSeparator
import com.metrolist.music.utils.joinToArtistString
import com.metrolist.music.utils.reportException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import com.metrolist.music.automotive.AlbumArtContentProvider
import com.metrolist.music.automotive.AudioDiag
import com.metrolist.music.automotive.LogBuffer
import kotlinx.coroutines.withTimeoutOrNull

class MediaLibrarySessionCallback
@Inject
constructor(
    @ApplicationContext val context: Context,
    val database: MusicDatabase,
    val downloadUtil: DownloadUtil,
) : MediaLibrarySession.Callback {
    // SupervisorJob: 브라우즈 future 하나가 실패해도 이후 차량 요청 전체가 취소되지 않게.
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val ioScope = scope + Dispatchers.IO
    lateinit var service: MusicService
    var toggleLike: () -> Unit = {}
    var toggleStartRadio: () -> Unit = {}
    var toggleLibrary: () -> Unit = {}
    var addToTargetPlaylist: () -> Unit = {}

    @Volatile
    private var lastSearchSongs: List<SongItem> = emptyList()

    // 차량에 보여준 곡 목록(필터 적용 후) — parentId → 목록. 곡을 누르면 네트워크·DB 없이 이걸 그대로 큐로 쓴다.
    // 예전엔 누를 때마다 같은 목록을 YouTube 에서 처음부터 다시 받았다(좋아요 목록은 연속 페이지 최대 50회 직렬).
    private val shownSongLists = CoalescingCache<String, List<SongItem>>(capacity = 12)

    // 홈 피드(4페이지 직렬, 2.5~4초). 열 때마다 다시 받던 것을 10분 캐시하고 동시 요청을 하나로 합친다.
    // 페이지는 앞 응답의 continuation 토큰이 있어야 다음을 받을 수 있어 병렬화는 불가능하다. 홈이 갱신된 뒤에도
    // 차량이 들고 있는 예전 폴더·곡을 찾을 수 있게 직전 스냅샷도 보관한다.
    private val homeFeed = CoalescingCache<String, HomeSnapshot<HomePage.Section>>(capacity = 1, keepPrevious = true)

    // onSetMediaItems 마다 올린다. 누른 곡부터 재생한 뒤 나머지를 붙이는 작업이나 늦게 끝난 이전 선택이
    // 그 사이 새 선택을 덮지 않게.
    private val playRequestGeneration = AtomicLong()

    init {
        // 로그인·로그아웃·계정 변경 시 이전 계정의 홈/목록을 보여주거나 큐로 쓰지 않게 비운다.
        // 쿠키는 로그인·로그아웃 때만 바뀌므로 추가 요청은 다음에 열 때 1회뿐이다(차량에 다시 그리라고 알리지는 않음).
        scope.launch {
            context.dataStore.data
                .map { it[InnerTubeCookieKey] }
                .distinctUntilChanged()
                .drop(1) // 구독 시작 시 현재 값 1회는 건너뜀
                .collect {
                    shownSongLists.clear()
                    homeFeed.clear()
                    lastSearchSongs = emptyList()
                    LogBuffer.log("계정(쿠키) 변경 → 브라우즈 캐시 비움")
                }
        }
    }

    private val browseArtSize: Int
        get() = AlbumArtContentProvider.browseArtSizePx

    fun release() {
        scope.cancel()
    }

    /**
     * SongItem 을 MediaItem 으로 변환.
     * 썸네일은 ArtworkProvider 의 content:// URI 를 사용한다.
     */
    private fun SongItem.toCarMediaItem(parentId: String): MediaItem {
        return MediaItem.Builder()
            .setMediaId("$parentId/$id")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(artists.joinToString(", ") { it.name })
                    .setArtist(artists.joinToString(", ") { it.name })
                    .setArtworkUri(thumbnail?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build()
            ).build()
    }

    /**
     * 브라우저블 MediaItem (Artists/Albums 폴더용) 을 만든다.
     * 썸네일은 ArtworkProvider 의 content:// URI 를 사용한다.
     */
    private fun browsableMediaItemWithArtwork(
        id: String,
        title: String,
        subtitle: String?,
        artworkUrl: String?,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_MUSIC,
    ): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtist(subtitle)
                    .setArtworkUri(artworkUrl?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                    .setIsPlayable(false)
                    .setIsBrowsable(true)
                    .setMediaType(mediaType)
                    .build()
            ).build()
    }

    override fun onConnect(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
        val connectionResult = super.onConnect(session, controller)
        return MediaSession.ConnectionResult.accept(
            connectionResult.availableSessionCommands
                .buildUpon()
                .add(MediaSessionConstants.CommandToggleLike)
                .add(MediaSessionConstants.CommandToggleStartRadio)
                .add(MediaSessionConstants.CommandToggleLibrary)
                .add(MediaSessionConstants.CommandToggleShuffle)
                .add(MediaSessionConstants.CommandToggleRepeatMode)
                .add(MediaSessionConstants.CommandAddToTargetPlaylist)
                .add(MediaSessionConstants.CommandDiagMark)
                .build(),
            connectionResult.availablePlayerCommands,
        )
    }

    override fun onCustomCommand(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            MediaSessionConstants.ACTION_TOGGLE_LIKE -> {
                toggleLike()
                // 차에서 좋아요를 바꾸면 좋아요 탭 목록을 다음에 열 때 새로 받는다.
                shownSongLists.markStale(LIKED_PARENT_ID)
            }
            MediaSessionConstants.ACTION_TOGGLE_START_RADIO -> toggleStartRadio()
            MediaSessionConstants.ACTION_TOGGLE_LIBRARY -> toggleLibrary()
            MediaSessionConstants.ACTION_TOGGLE_SHUFFLE -> session.player.shuffleModeEnabled =
                !session.player.shuffleModeEnabled

            MediaSessionConstants.ACTION_TOGGLE_REPEAT_MODE -> session.player.toggleRepeatMode()
            MediaSessionConstants.ACTION_ADD_TO_TARGET_PLAYLIST -> addToTargetPlaylist()
            MediaSessionConstants.ACTION_DIAG_MARK -> com.metrolist.music.automotive.AudioDiag.mark("미디어센터 버튼")
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo
    ): ListenableFuture<MediaItemsWithStartPosition> =
        Futures.immediateFuture(
            MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET),
        )

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        // 차량이 보내는 root hint 전체 로깅 (EXTRA_MEDIA_ART_SIZE_HINT_PIXELS 확인용)
        LogBuffer.log("onGetLibraryRoot 호출됨, controller=${browser.packageName}")
        val extras = params?.extras
        if (extras != null) {
            LogBuffer.log("rootHints 키 개수: ${extras.keySet().size}")
            extras.keySet().forEach { key ->
                LogBuffer.log("rootHint: $key = ${extras.get(key)}")
            }
            // 차량이 원하는 목록 아트 크기(폴스타4 = 256). 브라우즈 카드 아트를 이 크기로 받는다(예전 544 고정).
            AlbumArtContentProvider.onBrowseRootHint(extras.getInt(MEDIA_ART_SIZE_HINT_KEY, 0))
        } else {
            LogBuffer.log("rootHints 없음 (params or extras null)")
        }
        // 전역 콘텐츠 스타일 힌트.
        // 폴스타4 등 일부 OEM 차량은 개별 MediaItem 의 CONTENT_STYLE_BROWSABLE_HINT 를 무시하고
        // 이 root(전역) 설정만 본다. 그래서 여기에 그리드 힌트를 박아야 큰 카드로 표시된다.
        val rootExtras = android.os.Bundle().apply {
            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2)  // 2 = 그리드
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1)   // 1 = 리스트 (곡은 목록으로)
        }
        val mergedParams = MediaLibraryService.LibraryParams.Builder()
            .setExtras(
                (params?.extras ?: android.os.Bundle()).apply { putAll(rootExtras) }
            )
            .build()

        return Futures.immediateFuture(
            LibraryResult.ofItem(
                MediaItem
                    .Builder()
                    .setMediaId(MusicService.ROOT)
                    .setMediaMetadata(
                        MediaMetadata
                            .Builder()
                            .setIsPlayable(false)
                            .setIsBrowsable(false)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                            .build(),
                    ).build(),
                mergedParams,
            ),
        )
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
        scope.future(Dispatchers.IO) {
            LogBuffer.log("onGetChildren: parentId=$parentId")

            // 차량 시동 직후엔 player나 네트워크가 아직 준비 안 됐을 수 있다.
            // 최대 5초까지 짧은 대기 후 진행. 그래도 준비 안 되면 ofError 반환.
            val waitStart = System.currentTimeMillis()
            val maxWaitMs = 5000L
            val pollIntervalMs = 200L
            while (System.currentTimeMillis() - waitStart < maxWaitMs) {
                val playerReady = service.isPlayerReady.value
                val networkReady = service.isNetworkConnected.value
                if (playerReady && networkReady) break
                kotlinx.coroutines.delay(pollIntervalMs)
            }
            val waited = System.currentTimeMillis() - waitStart
            val finalPlayerReady = service.isPlayerReady.value
            val finalNetworkReady = service.isNetworkConnected.value
            LogBuffer.log("onGetChildren 준비 대기 종료: ${waited}ms, player=$finalPlayerReady, network=$finalNetworkReady")

            if (!finalPlayerReady || !finalNetworkReady) {
                LogBuffer.log("onGetChildren: 준비 안 됨 → ofError 반환 (parentId=$parentId)")
                return@future LibraryResult.ofError(SessionError.ERROR_SESSION_DISCONNECTED)
            }

            val items: List<MediaItem> = when (parentId) {
                MusicService.ROOT -> {
                    val sectionsRaw = context.dataStore.get(
                        AndroidAutoSectionsOrderKey,
                        serializeSections(AndroidAutoSection.values().map { it to true })
                    )
                    val sections = listOf(
                        AndroidAutoSection.HOME to true,  // Home (맨 앞으로)
                        AndroidAutoSection.LIKED to true,
                        AndroidAutoSection.ARTISTS to true,
                        AndroidAutoSection.PLAYLISTS to true,
                    )
                    val showYoutubePlaylists = context.dataStore.get(AndroidAutoYouTubePlaylistsKey, false)
                    val rootItems = sections
                        .filter { (_, enabled) -> enabled }
                        .ifEmpty { listOf(AndroidAutoSection.LIKED to true) }
                        .map { (section, _) ->
                            when (section) {
                                AndroidAutoSection.LIKED -> browsableMediaItem(
                                    "${MusicService.PLAYLIST}/${PlaylistEntity.LIKED_PLAYLIST_ID}",
                                    context.getString(R.string.liked_songs),
                                    null,
                                    drawableUri(R.drawable.favorite),
                                    MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                )
                                AndroidAutoSection.SONGS -> browsableMediaItem(
                                    MusicService.SONG,
                                    context.getString(R.string.songs),
                                    null,
                                    drawableUri(R.drawable.music_note),
                                    MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                )
                                AndroidAutoSection.ARTISTS -> browsableMediaItem(
                                    MusicService.ARTIST,
                                    context.getString(R.string.artists),
                                    null,
                                    drawableUri(R.drawable.artist),
                                    MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
                                )
                                AndroidAutoSection.ALBUMS -> browsableMediaItem(
                                    MusicService.ALBUM,
                                    context.getString(R.string.albums),
                                    null,
                                    drawableUri(R.drawable.album),
                                    MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
                                )
                                AndroidAutoSection.PLAYLISTS -> browsableMediaItem(
                                    MusicService.PLAYLIST,
                                    context.getString(R.string.playlists),
                                    null,
                                    drawableUri(R.drawable.queue_music),
                                    MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                                )
                                AndroidAutoSection.HOME -> browsableMediaItem(
                                    MusicService.RECOMMENDED,
                                    context.getString(R.string.android_auto_recommended),
                                    null,
                                    drawableUri(R.drawable.home_filled),
                                    MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                                )
                            }
                        }
                    LogBuffer.log("ROOT tabs count=${rootItems.size}, names=${rootItems.map { it.mediaMetadata.title }}")
                    if (showYoutubePlaylists) {
                        rootItems + browsableMediaItem(
                            MusicService.YOUTUBE_PLAYLIST,
                            context.getString(R.string.mixes),
                            null,
                            drawableUri(R.drawable.explore_outlined),
                            MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
                        )
                    } else {
                        rootItems
                    }
                }

                MusicService.SONG -> {
                    val songs = shownSongList(MusicService.SONG).orEmpty()
                    listOf(shuffleItem(MusicService.SONG)) + songs.map { it.toCarMediaItem(MusicService.SONG) }
                }

                MusicService.ARTIST -> {
                    val artistStart = System.currentTimeMillis()
                    LogBuffer.log("YouTube.library(corpus_artists) + libraryPodcastChannels 호출 시작")

                    // 1) 음악 아티스트 구독
                    val musicArtists: List<ArtistItem> = try {
                        withTimeoutOrNull(10_000) {
                            YouTube.library("FEmusic_library_corpus_artists").completed().getOrNull()
                                ?.items?.filterIsInstance<ArtistItem>()
                        }
                    } catch (e: Exception) {
                        LogBuffer.log("corpus_artists 실패: ${e.message}")
                        null
                    } ?: emptyList()

                    // 2) 일반 채널 구독 (음악 아닌 채널)
                    val otherChannels: List<ArtistItem> = try {
                        withTimeoutOrNull(10_000) {
                            YouTube.libraryPodcastChannels().getOrNull()
                                ?.items?.filterIsInstance<ArtistItem>()
                        }
                    } catch (e: Exception) {
                        LogBuffer.log("libraryPodcastChannels 실패: ${e.message}")
                        null
                    } ?: emptyList()

                    // 3) 음악 아티스트만 사용 (일반 채널 제외)
                    val artistList: List<ArtistItem> =
                        musicArtists.distinctBy { it.id }

                    LogBuffer.log("ARTIST 음악=${musicArtists.size}, 일반채널=${otherChannels.size}, 합계=${artistList.size}")
                    LogBuffer.log("ARTIST count=${artistList.size}, first=${artistList.firstOrNull()?.title}")

                    artistList.map { artist ->
                        // 그리드 형식 hint 박아서 큰 카드로 표시 (공식 YouTube Music 처럼)
                        // 추가로 ALBUM_ART_URI/ART_URI/DISPLAY_ICON_URI 3개 키에 직접 박아 차량이 고화질 처리하게 함
                        // 크기·형식은 provider 가 차량 힌트 크기에 맞춰 바꾼다(정사각형 크롭은 CDN 이 해 줘서 재인코딩 없음).
                        val artworkUri = artist.thumbnail
                            ?.toUri()
                            ?.let { AlbumArtContentProvider.mapUriCrop(it, size = browseArtSize) }

                        val extras = android.os.Bundle().apply {
                            putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2)
                            putInt("android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT", 2)
                            // 3가지 메타데이터 키에 똑같이 박기 (코덱스 해결책 핵심)
                            if (artworkUri != null) {
                                val uriString = artworkUri.toString()
                                putString("android.media.metadata.DISPLAY_ICON_URI", uriString)
                                putString("android.media.metadata.ALBUM_ART_URI", uriString)
                                putString("android.media.metadata.ART_URI", uriString)
                            }
                        }

                        MediaItem.Builder()
                            .setMediaId("${MusicService.ARTIST}/${artist.id}")
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(artist.title)
                                    .setSubtitle("Artist")
                                    .setArtist("Artist")
                                    .setArtworkUri(artworkUri)
                                    .setIsPlayable(false)
                                    .setIsBrowsable(true)
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_ARTIST)
                                    .setExtras(extras)
                                    .build()
                            ).build()
                    }
                }

                MusicService.ALBUM -> {
                    val albumList: List<AlbumItem> = try {
                        withTimeoutOrNull(10_000) {
                            YouTube.library("FEmusic_liked_albums").completed().getOrNull()
                                ?.items?.filterIsInstance<AlbumItem>()
                                ?: emptyList()
                        } ?: run {
                            LogBuffer.log("YouTube.library(ALBUM) 타임아웃 (10초)")
                            emptyList()
                        }
                    } catch (e: Exception) {
                        reportException(e)
                        emptyList()
                    }

                    albumList.map { album ->
                        browsableMediaItemWithArtwork(
                            "${MusicService.ALBUM}/${album.id}",
                            album.title,
                            album.artists?.joinToString(", ") { it.name },
                            album.thumbnail,
                            MediaMetadata.MEDIA_TYPE_ALBUM,
                        )
                    }
                }

                MusicService.PLAYLIST -> {
                    // YouTube 라이브러리에 저장/생성한 실제 플레이리스트만 표시
                    val ytPlaylistStart = System.currentTimeMillis()
                    LogBuffer.log("YouTube.library(FEmusic_liked_playlists) 호출 시작")
                    val ytPlaylists: List<PlaylistItem> = try {
                        val result = withTimeoutOrNull(10_000) {
                            YouTube.library("FEmusic_liked_playlists").completed().getOrNull()
                                ?.items?.filterIsInstance<PlaylistItem>()
                                ?: emptyList()
                        } ?: run {
                            LogBuffer.log("YouTube.library(PLAYLIST) 타임아웃 (10초)")
                            emptyList()
                        }
                        LogBuffer.log("YouTube.library(FEmusic_liked_playlists) 완료, ${System.currentTimeMillis() - ytPlaylistStart}ms, playlists=${result.size}")
                        result
                    } catch (e: Exception) {
                        LogBuffer.log("YouTube.library(FEmusic_liked_playlists) 실패: ${e.message}")
                        reportException(e)
                        emptyList()
                    }

                    ytPlaylists
                        // 자동 플레이리스트(좋아요 음악 LM, 나중에 들을 에피소드 SE) 제외
                        .filterNot { it.id == "LM" || it.id == "SE" || it.id == "VLLM" || it.id == "VLSE" }
                        .map { playlist ->
                            // YouTube 플레이리스트는 YOUTUBE_PLAYLIST 경로로 (클릭 시 YouTube.playlist() 로 곡 로드)
                            browsableMediaItemWithArtwork(
                                "${MusicService.YOUTUBE_PLAYLIST}/${playlist.id}",
                                playlist.title,
                                playlist.author?.name,
                                playlist.thumbnail,
                                MediaMetadata.MEDIA_TYPE_PLAYLIST,
                            )
                        }
                }

                MusicService.YOUTUBE_PLAYLIST -> {
                    if (!context.dataStore.get(AndroidAutoYouTubePlaylistsKey, false)) {
                        emptyList()
                    } else {
                        try {
                            val allSections = homeSections().orEmpty()

                            val savedBrowseIds = database.playlistsByCreateDateAsc()
                                .first()
                                .mapNotNullTo(mutableSetOf()) { it.playlist.browseId }

                            val playlists = allSections
                                .flatMap { it.items }
                                .filterIsInstance<PlaylistItem>()
                                .filterNot { it.id in savedBrowseIds }
                                .distinctBy { it.id }

                            playlists.map { playlist ->
                                browsableMediaItemWithArtwork(
                                    "${MusicService.YOUTUBE_PLAYLIST}/${playlist.id}",
                                    playlist.title,
                                    playlist.author?.name,
                                    playlist.thumbnail,
                                    MediaMetadata.MEDIA_TYPE_PLAYLIST,
                                )
                            }

                        } catch (e: Exception) {
                            reportException(e)
                            emptyList()
                        }
                    }
                }

                MusicService.RECOMMENDED -> {
                    try {
                        // 폴더를 누르면(HOME_SECTION) 이 스냅샷을 그대로 쓰고, 곡을 누르면 여기 곡들이 큐가 된다.
                        val allSections = homeSections().orEmpty()

                        // 홈 탭 = 섹션마다 폴더 하나. 폴더를 누르면 그 섹션 내용이 나오는 2단 구조.
                        val items = mutableListOf<MediaItem>()
                        val seenTitles = mutableSetOf<String>()

                        allSections.forEach { section ->
                            val title = section.title
                            if (title.isNullOrBlank()) return@forEach
                            if (!seenTitles.add(title)) return@forEach

                            val firstThumb = section.items.firstOrNull()?.let { item ->
                                when (item) {
                                    is SongItem -> item.thumbnail
                                    is PlaylistItem -> item.thumbnail
                                    is AlbumItem -> item.thumbnail
                                    is ArtistItem -> item.thumbnail
                                    else -> null
                                }
                            }

                            val encodedTitle = java.net.URLEncoder.encode(title, "UTF-8")
                            val folderExtras = android.os.Bundle().apply {
                                putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 2)  // 2 = 그리드(큰 카드)
                                putInt("android.media.browse.CONTENT_STYLE_SINGLE_ITEM_HINT", 2)
                            }
                            val folder = MediaItem.Builder()
                                .setMediaId("${MusicService.RECOMMENDED}/HOME_SECTION/$encodedTitle")
                                .setMediaMetadata(
                                    MediaMetadata.Builder()
                                        .setTitle(title)
                                        .setArtworkUri(firstThumb?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                                        .setIsPlayable(false)
                                        .setIsBrowsable(true)
                                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                                        .setExtras(folderExtras)
                                        .build()
                                ).build()
                            items.add(folder)
                        }

                        LogBuffer.log("HOME 폴더 ${items.size}개 생성")
                        items
                    } catch (e: Exception) {
                        reportException(e)
                        emptyList()
                    }
                }

                else -> {
                    when {
                        parentId.startsWith("${MusicService.ARTIST}/") ||
                            parentId.startsWith("${MusicService.ALBUM}/") ||
                            parentId == LIKED_PARENT_ID ||
                            parentId.startsWith("${MusicService.YOUTUBE_PLAYLIST}/") -> {
                            val songs =
                                if (parentId == LIKED_PARENT_ID) {
                                    // 좋아요가 많으면 다 받는 데 10초를 넘길 수 있다. 화면은 10초만 기다리고(그동안은 셔플만 또는
                                    // 이전 목록), 로드는 끝까지 진행돼 캐시되므로 다시 열면 합류하거나 캐시를 쓴다.
                                    withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) { shownSongList(parentId) }
                                        ?: shownSongLists.peek(parentId)
                                } else {
                                    shownSongList(parentId)
                                }.orEmpty()
                            listOf(shuffleItem(parentId)) + songs.map { it.toCarMediaItem(parentId) }
                        }

                        parentId.startsWith("${MusicService.PLAYLIST}/") -> {
                            val playlistId = parentId.removePrefix("${MusicService.PLAYLIST}/")
                            val songs: List<Song> = when (playlistId) {
                                PlaylistEntity.DOWNLOADED_PLAYLIST_ID -> {
                                    val downloads = downloadUtil.downloads.value
                                    database
                                        .allSongs()
                                        .flowOn(Dispatchers.IO)
                                        .map { allSongs ->
                                            allSongs.filter {
                                                downloads[it.id]?.state == Download.STATE_COMPLETED
                                            }
                                        }.map { filteredSongs ->
                                            filteredSongs
                                                .map { it to downloads[it.id] }
                                                .sortedBy { it.second?.updateTimeMs ?: 0L }
                                                .map { it.first }
                                        }.first()
                                }
                                else -> database.playlistSongs(playlistId).map { list ->
                                    list.map { it.song }
                                }.first()
                            }

                            listOf(shuffleItem(parentId)) + songs.map { it.toMediaItem(parentId) }
                        }

                        parentId.startsWith("${MusicService.RECOMMENDED}/HOME_SECTION/") -> {
                            val encoded = parentId.removePrefix("${MusicService.RECOMMENDED}/HOME_SECTION/")
                            val targetTitle = try { java.net.URLDecoder.decode(encoded, "UTF-8") } catch (e: Exception) { encoded }
                            LogBuffer.log("HOME_SECTION 열기: '$targetTitle'")

                            // 홈 탭에서 받아 둔 스냅샷 우선(재호출 없이 즉시 열림). 폴더 ID 가 섹션 제목 기준이라,
                            // 그사이 홈이 갱신됐으면 차량이 들고 있는 예전 폴더는 직전 스냅샷에서 찾는다.
                            val snapshots = listOfNotNull(homeFeed.peek(HOME_FEED_KEY)?.sections, homeFeed.peekPrevious(HOME_FEED_KEY)?.sections)
                                .ifEmpty {
                                    LogBuffer.log("HOME_SECTION: 캐시 비어있음, home 재호출")
                                    listOfNotNull(homeSections())
                                }
                            val target = snapshots.firstNotNullOfOrNull { sections ->
                                sections.firstOrNull { it.title == targetTitle }
                            }
                            if (target == null) {
                                LogBuffer.log("HOME_SECTION '$targetTitle' 못 찾음")
                                emptyList()
                            } else {
                                val result = mutableListOf<MediaItem>()
                                target.items.forEach { ytItem ->
                                    val mi: MediaItem? = when (ytItem) {
                                        is SongItem -> MediaItem.Builder()
                                            .setMediaId("${MusicService.RECOMMENDED}/${ytItem.id}")
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(ytItem.title)
                                                    .setSubtitle(ytItem.artists.joinToString(", ") { it.name })
                                                    .setArtist(ytItem.artists.joinToString(", ") { it.name })
                                                    .setArtworkUri(ytItem.thumbnail?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                                                    .setIsPlayable(true)
                                                    .setIsBrowsable(false)
                                                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                                    .build()
                                            ).build()
                                        is PlaylistItem ->
                                            if (ytItem.id == "LM" || ytItem.id == "SE" || ytItem.id == "VLLM" || ytItem.id == "VLSE") null
                                            else MediaItem.Builder()
                                                .setMediaId("${MusicService.YOUTUBE_PLAYLIST}/${ytItem.id}")
                                                .setMediaMetadata(
                                                    MediaMetadata.Builder()
                                                        .setTitle(ytItem.title)
                                                        .setSubtitle(ytItem.author?.name)
                                                        .setArtist(ytItem.author?.name)
                                                        .setArtworkUri(ytItem.thumbnail?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                                                        .setIsPlayable(false)
                                                        .setIsBrowsable(true)
                                                        .setMediaType(MediaMetadata.MEDIA_TYPE_PLAYLIST)
                                                        .build()
                                                ).build()
                                        is AlbumItem -> MediaItem.Builder()
                                            .setMediaId("${MusicService.ALBUM}/${ytItem.browseId}")
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(ytItem.title)
                                                    .setSubtitle(ytItem.artists?.joinToString(", ") { it.name })
                                                    .setArtist(ytItem.artists?.joinToString(", ") { it.name })
                                                    .setArtworkUri(ytItem.thumbnail?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                                                    .setIsPlayable(false)
                                                    .setIsBrowsable(true)
                                                    .setMediaType(MediaMetadata.MEDIA_TYPE_ALBUM)
                                                    .build()
                                            ).build()
                                        is ArtistItem -> MediaItem.Builder()
                                            .setMediaId("${MusicService.ARTIST}/${ytItem.id}")
                                            .setMediaMetadata(
                                                MediaMetadata.Builder()
                                                    .setTitle(ytItem.title)
                                                    .setSubtitle("Artist")
                                                    .setArtist("Artist")
                                                    .setArtworkUri(ytItem.thumbnail?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                                                    .setIsPlayable(false)
                                                    .setIsBrowsable(true)
                                                    .setMediaType(MediaMetadata.MEDIA_TYPE_ARTIST)
                                                    .build()
                                            ).build()
                                        else -> null
                                    }
                                    if (mi != null) result.add(mi)
                                }
                                LogBuffer.log("HOME_SECTION '$targetTitle' 아이템 ${result.size}개")
                                result
                            }
                        }

                        parentId.startsWith("${MusicService.RECOMMENDED}/") -> {
                            try {
                                val songs = recommendedSongs(homeSections())
                                listOf(shuffleItem(MusicService.RECOMMENDED)) +
                                    songs.map { it.toCarMediaItem(MusicService.RECOMMENDED) }
                            } catch (e: Exception) {
                                reportException(e)
                                emptyList()
                            }
                        }

                        else -> emptyList()
                    }
                }
            }

            LibraryResult.ofItemList(items, params)
        }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> =
        scope.future(Dispatchers.IO) {
            try {
                database.song(mediaId).first()?.toMediaItem()?.let {
                    LibraryResult.ofItem(it, null)
                } ?: LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
            } catch (e: Exception) {
                reportException(e)
                LibraryResult.ofError(SessionError.ERROR_UNKNOWN)
            }
        }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<Void>> {
        scope.future(Dispatchers.IO) {
            try {
                LogBuffer.log("onSearch 호출됨: query=$query")
                val onlineResults = YouTube.search(query, YouTube.SearchFilter.FILTER_SONG)
                    .getOrNull()
                    ?.items
                    ?.filterIsInstance<SongItem>()
                    ?: emptyList()
                LogBuffer.log("onSearch: ${onlineResults.size}개 결과")
                session.notifySearchResultChanged(browser, query, onlineResults.size, params)
            } catch (e: Exception) {
                LogBuffer.log("onSearch 실패: ${e.message}")
                session.notifySearchResultChanged(browser, query, 0, params)
            }
        }
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: MediaLibraryService.LibraryParams?
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return scope.future(Dispatchers.IO) {
            if (query.isEmpty()) {
                return@future LibraryResult.ofItemList(emptyList<MediaItem>(), params)
            }

            try {
                LogBuffer.log("onGetSearchResult: query=$query")
                val searchStart = System.currentTimeMillis()

                // 1. searchSummary 로 Top result 받기
                val summaryPage = YouTube.searchSummary(query).getOrNull()
                val topResultItems = summaryPage?.summaries
                    ?.firstOrNull { it.title.contains("Top", ignoreCase = true) || it.title.contains("최상", ignoreCase = true) }
                    ?.items
                    ?: emptyList()
                LogBuffer.log("Top result: ${topResultItems.size}개")

                // 2. 카테고리별 검색 병렬 호출 (각 필터로)
                val songsResult = YouTube.search(query, YouTube.SearchFilter.FILTER_SONG).getOrNull()
                    ?.items?.filterIsInstance<SongItem>()
                    ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                    ?.filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                    ?: emptyList()
                LogBuffer.log("Songs: ${songsResult.size}개")

                val albumsResult = YouTube.search(query, YouTube.SearchFilter.FILTER_ALBUM).getOrNull()
                    ?.items?.filterIsInstance<AlbumItem>()
                    ?: emptyList()
                LogBuffer.log("Albums: ${albumsResult.size}개")

                val artistsResult = YouTube.search(query, YouTube.SearchFilter.FILTER_ARTIST).getOrNull()
                    ?.items?.filterIsInstance<ArtistItem>()
                    ?: emptyList()
                LogBuffer.log("Artists: ${artistsResult.size}개")

                val videosResult = YouTube.search(query, YouTube.SearchFilter.FILTER_VIDEO).getOrNull()
                    ?.items?.filterIsInstance<SongItem>()
                    ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                    ?: emptyList()
                LogBuffer.log("Videos: ${videosResult.size}개")

                LogBuffer.log("카테고리별 검색 완료: ${System.currentTimeMillis() - searchStart}ms")

                // 3. 각 섹션을 그룹 hint 박아서 합치기
                val items = mutableListOf<MediaItem>()
                val allSongs = mutableListOf<SongItem>()

                fun addItem(ytItem: Any, groupHint: String) {
                    val mediaId: String
                    val itemTitle: String
                    val itemSubtitle: String?
                    val itemThumbnail: String?
                    val isPlayable: Boolean
                    val isBrowsable: Boolean
                    val mediaType: Int

                    when (ytItem) {
                        is SongItem -> {
                            mediaId = "${MusicService.SEARCH}/$query/${ytItem.id}"
                            itemTitle = ytItem.title
                            itemSubtitle = ytItem.artists.joinToString(", ") { it.name }
                            itemThumbnail = ytItem.thumbnail
                            isPlayable = true
                            isBrowsable = false
                            mediaType = MediaMetadata.MEDIA_TYPE_MUSIC
                            allSongs.add(ytItem)
                        }
                        is AlbumItem -> {
                            mediaId = "${MusicService.ALBUM}/${ytItem.browseId}"
                            itemTitle = ytItem.title
                            itemSubtitle = ytItem.artists?.joinToString(", ") { it.name }
                            itemThumbnail = ytItem.thumbnail
                            isPlayable = false
                            isBrowsable = true
                            mediaType = MediaMetadata.MEDIA_TYPE_ALBUM
                        }
                        is ArtistItem -> {
                            mediaId = "${MusicService.ARTIST}/${ytItem.id}"
                            itemTitle = ytItem.title
                            itemSubtitle = null
                            itemThumbnail = ytItem.thumbnail
                            isPlayable = false
                            isBrowsable = true
                            mediaType = MediaMetadata.MEDIA_TYPE_ARTIST
                        }
                        is PlaylistItem -> {
                            mediaId = "${MusicService.YOUTUBE_PLAYLIST}/${ytItem.id}"
                            itemTitle = ytItem.title
                            itemSubtitle = ytItem.author?.name
                            itemThumbnail = ytItem.thumbnail
                            isPlayable = false
                            isBrowsable = true
                            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST
                        }
                        else -> return
                    }

                    val extras = android.os.Bundle().apply {
                        putString("android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT", groupHint)
                    }

                    items.add(
                        MediaItem.Builder()
                            .setMediaId(mediaId)
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(itemTitle)
                                    .setSubtitle(itemSubtitle)
                                    .setArtist(itemSubtitle)
                                    .setArtworkUri(itemThumbnail?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                                    .setIsPlayable(isPlayable)
                                    .setIsBrowsable(isBrowsable)
                                    .setMediaType(mediaType)
                                    .setExtras(extras)
                                    .build()
                            )
                            .build()
                    )
                }

                // 순서대로 추가: Top result → Songs → Albums → Artists → Videos
                topResultItems.forEach { addItem(it, "Top result") }
                songsResult.forEach { addItem(it, "Songs") }
                albumsResult.forEach { addItem(it, "Albums") }
                artistsResult.forEach { addItem(it, "Artists") }
                videosResult.forEach { addItem(it, "Videos") }

                lastSearchSongs = allSongs.distinctBy { it.id }
                LogBuffer.log("SEARCH lastSearchSongs 저장: 총 ${lastSearchSongs.size}곡")
                LogBuffer.log("SEARCH items 총 ${items.size}개")

                LibraryResult.ofItemList(items, params)

            } catch (e: Exception) {
                LogBuffer.log("onGetSearchResult 실패: ${e.message}")
                reportException(e)
                LibraryResult.ofItemList(emptyList<MediaItem>(), params)
            }
        }
    }
    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> =
        scope.future(Dispatchers.IO) {
            LogBuffer.log("onSetMediaItems called: mediaId=${mediaItems.firstOrNull()?.mediaId}, count=${mediaItems.size}")
            // 새 재생 요청은 모두 이전의 대기 중인 선택과 목록 붙이기를 무효화한다
            val generation = playRequestGeneration.incrementAndGet()
            val result = resolveSetMediaItems(mediaItems, startPositionMs, generation)
            val latest = playRequestGeneration.get()
            // 세대 확인과 '빈 결과 = 실패' 처리를 반환 지점 한 곳에 모은다. 늦게 끝난 이전 선택(목록 대기 중이던 탭)이
            // 더 최근 선택을 덮거나, 실패·타임아웃이 빈 큐로 지금 재생을 지우지 않게.
            if (!BrowseQueue.isApplicable(generation, latest, result?.mediaItems?.size ?: 0)) {
                val why = if (generation != latest) "더 최근 선택이 있음" else "곡 목록 없음"
                LogBuffer.log("차량 곡 선택 적용 안 함($why): ${mediaItems.firstOrNull()?.mediaId}")
                // 차량(legacy) 경로는 실패한 future 를 무시하고 플레이어를 건드리지 않는다. 빈 목록을 돌려주면 지금 재생이 지워진다.
                throw IllegalStateException("곡 선택 적용 안 함: $why")
            }
            // 차량이 큐를 통째로 바꾼다: Media3 가 이 결과를 넣기 전에(메인에서) 예전 큐(라디오 등)의 이어 받기를 끊는다.
            // 그러지 않으면 누른 곡 하나짜리 큐가 곧바로 예전 큐의 다음 페이지(/next)를 불러 붙인다.
            withContext(Dispatchers.Main) { service.detachQueueSource() }
            checkNotNull(result)
        }

    /** 차량에서 고른 항목으로 큐를 만든다. 만들 수 없으면(경로 오류·목록 없음·실패) null. */
    private suspend fun resolveSetMediaItems(
        mediaItems: List<MediaItem>,
        startPositionMs: Long,
        generation: Long,
    ): MediaItemsWithStartPosition? {
        val voiceQuery = mediaItems.firstOrNull()?.requestMetadata?.searchQuery

        val path = if (!voiceQuery.isNullOrBlank()) {
            listOf(MusicService.SEARCH, voiceQuery, "")
        } else {
            mediaItems.firstOrNull()?.mediaId?.split("/")
        } ?: return null

        val tappedMediaId = mediaItems.firstOrNull()?.mediaId.orEmpty()

        return when (path.firstOrNull()) {
            MusicService.SONG,
            MusicService.ARTIST,
            MusicService.ALBUM,
            MusicService.YOUTUBE_PLAYLIST,
            -> playFromSongList(tappedMediaId, startPositionMs, generation)

            MusicService.PLAYLIST -> {
                val songId = path.getOrNull(2) ?: return null
                val playlistId = path.getOrNull(1) ?: return null

                if (playlistId == PlaylistEntity.LIKED_PLAYLIST_ID) {
                    return playFromSongList(tappedMediaId, startPositionMs, generation)
                }

                val songs: List<Song> = when (playlistId) {
                    PlaylistEntity.DOWNLOADED_PLAYLIST_ID -> {
                        val downloads = downloadUtil.downloads.value
                        database
                            .allSongs()
                            .flowOn(Dispatchers.IO)
                            .map { allSongs ->
                                allSongs.filter {
                                    downloads[it.id]?.state == Download.STATE_COMPLETED
                                }
                            }.map { filteredSongs ->
                                filteredSongs
                                    .map { it to downloads[it.id] }
                                    .sortedBy { it.second?.updateTimeMs ?: 0L }
                                    .map { it.first }
                            }.first()
                    }
                    else -> database.playlistSongs(playlistId).map { list ->
                        list.map { it.song }
                    }.first()
                }

                if (songId == MusicService.SHUFFLE_ACTION) {
                    MediaItemsWithStartPosition(
                        songs.shuffled().map { it.toMediaItem() },
                        0,
                        C.TIME_UNSET
                    )
                } else {
                    MediaItemsWithStartPosition(
                        songs.map { it.toMediaItem() },
                        songs.indexOfFirst { it.id == songId }.takeIf { idx -> idx != -1 } ?: 0,
                        startPositionMs
                    )
                }
            }

            MusicService.RECOMMENDED -> {
                val songId = path.getOrNull(1) ?: return null
                val start = SystemClock.elapsedRealtime()
                // 홈이 그사이 갱신됐으면 차량이 보고 있던 곡은 직전 스냅샷에 있다.
                val current = recommendedSongs(homeFeed.peek(HOME_FEED_KEY)?.sections)
                val previous = recommendedSongs(homeFeed.peekPrevious(HOME_FEED_KEY)?.sections)
                if (songId == MusicService.SHUFFLE_ACTION) {
                    // 목록이 없으면 null(실패) — 빈 큐로 지금 재생을 지우지 않는다
                    val list = current.ifEmpty { previous }.ifEmpty { return null }
                    return MediaItemsWithStartPosition(list.shuffled().map { it.toMediaItem() }, 0, C.TIME_UNSET)
                }
                listOf(current, previous).firstNotNullOfOrNull { queueFrom(it, songId, C.TIME_UNSET) }
                    ?.let { return it }
                // 스냅샷에 없음(프로세스 재시작 직후 홈 로드 전, 두 번 갱신, 숨김 필터로 빠진 곡): DB 의 누른 곡 하나로 시작한다.
                // 엉뚱한 첫 곡을 틀거나 큐를 비우지 않는다(요청 없음).
                val tapped = runCatching { database.getSongById(songId) }.getOrNull()
                if (tapped == null) {
                    LogBuffer.log("홈 곡 $songId 를 스냅샷·DB 에서 못 찾음")
                    return null
                }
                logTapToQueue("누른 곡 먼저", MusicService.RECOMMENDED, start, 1)
                MediaItemsWithStartPosition(listOf(tapped.toMediaItem()), 0, C.TIME_UNSET)
            }

            MusicService.SEARCH -> {
                // mediaId = "search/검색어/곡id" 인데, 검색어에 '/'나 공백이 섞이면
                // split 결과가 밀려서 path[2]가 곡 id가 아니게 된다.
                // 곡 id는 항상 맨 마지막 조각이므로 last()로 가져온다.
                val songId = path.lastOrNull()?.takeIf { it.isNotBlank() } ?: return null
                // 검색어는 search/ 와 마지막 곡id 를 뺀 가운데 전부 (원래 '/'가 있었으면 복원)
                val searchQuery = if (path.size > 2) {
                    path.subList(1, path.size - 1).joinToString("/")
                } else {
                    path.getOrNull(1) ?: return null
                }

                val cachedSongs = lastSearchSongs
                if (cachedSongs.isNotEmpty()) {
                    val tIdx = cachedSongs.indexOfFirst { it.id == songId }
                    return MediaItemsWithStartPosition(
                        cachedSongs.map { it.toMediaItem() },
                        if (tIdx >= 0) tIdx else 0,
                        C.TIME_UNSET
                    )
                }

                val searchResults = mutableListOf<Song>()

                val localSongs = database.allSongs().first().filter { song ->
                    song.song.title.contains(searchQuery, ignoreCase = true) ||
                            song.artists.any { it.name.contains(searchQuery, ignoreCase = true) } ||
                            song.album?.title?.contains(searchQuery, ignoreCase = true) == true
                }

                val artistSongs = database.searchArtists(searchQuery).first().flatMap { artist ->
                    database.artistSongsByCreateDateAsc(artist.id).first()
                }

                val albumSongs = database.searchAlbums(searchQuery).first().flatMap { album ->
                    database.albumSongs(album.id).first()
                }

                val playlistSongs = database.searchPlaylists(searchQuery).first().flatMap { playlist ->
                    database.playlistSongs(playlist.id).first().map { it.song }
                }

                val allLocalSongs = (localSongs + artistSongs + albumSongs + playlistSongs)
                    .distinctBy { it.id }

                searchResults.addAll(allLocalSongs)

                try {
                    val onlineResults = YouTube.search(searchQuery, YouTube.SearchFilter.FILTER_SONG)
                        .getOrNull()
                        ?.items
                        ?.filterIsInstance<SongItem>()
                        ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                        ?.filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                        ?.filter { onlineSong ->
                            !allLocalSongs.any { localSong ->
                                localSong.id == onlineSong.id ||
                                        (localSong.song.title.equals(onlineSong.title, ignoreCase = true) &&
                                                localSong.artists.any { artist ->
                                                    onlineSong.artists.any {
                                                        it.name.equals(artist.name, ignoreCase = true)
                                                    }
                                                })
                            }
                        } ?: emptyList()

                    onlineResults.forEachIndexed { idx, songItem ->
                        LogBuffer.log("SEARCH 결과[$idx]: id=${songItem.id}, title=${songItem.title}")
                        try {
                            database.query { insert(songItem.toMediaMetadata()) }
                            database.song(songItem.id).first()?.let { newSong ->
                                searchResults.add(newSong)
                            }
                        } catch (e: Exception) {
                        }
                    }
                } catch (e: Exception) {
                    reportException(e)
                }

                if (searchResults.isEmpty()) {
                    return null
                }

                val targetIndex = searchResults.indexOfFirst { it.id == songId }

                MediaItemsWithStartPosition(
                    searchResults.map { it.toMediaItem() },
                    if (targetIndex >= 0) targetIndex else 0,
                    C.TIME_UNSET
                )
            }

            else -> null
        }
    }

    private fun shuffleItem(parentId: String): MediaItem =
        MediaItem.Builder()
            .setMediaId("$parentId/${MusicService.SHUFFLE_ACTION}")
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(context.getString(R.string.shuffle))
                    .setArtworkUri(drawableUri(R.drawable.shuffle))
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build()
            ).build()

    /**
     * 차량 목록 화면용 곡 목록. 차량은 뒤로 가기만 해도 상위 목록을 다시 요청하므로 짧게 캐시하고,
     * 같은 목록을 동시에 요청하면(화면 + 곡 선택) 한 번만 받는다.
     */
    private suspend fun shownSongList(parentId: String): List<SongItem>? {
        val age = shownSongLists.ageMs(parentId)
        val songs = shownSongLists.get(parentId, BROWSE_LIST_MAX_AGE_MS, ioScope) { loadSongList(parentId) }
        if (age != null && age < BROWSE_LIST_MAX_AGE_MS) LogBuffer.log("목록 캐시 사용: $parentId (${age / 1000}초 전, ${songs?.size ?: 0}곡)")
        return songs
    }

    /** parentId 에 해당하는 곡 목록을 YouTube 에서 받는다(화면과 큐가 같도록 필터까지). 실패·빈 목록이면 null. */
    private suspend fun loadSongList(parentId: String): List<SongItem>? {
        val start = SystemClock.elapsedRealtime()
        val songs =
            try {
                when {
                    parentId == MusicService.SONG -> loadLibrarySongs()
                    parentId == LIKED_PARENT_ID -> loadLikedSongs()
                    parentId.startsWith("${MusicService.ARTIST}/") ->
                        loadArtistSongs(parentId.removePrefix("${MusicService.ARTIST}/"))
                    parentId.startsWith("${MusicService.ALBUM}/") ->
                        withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) {
                            YouTube.album(parentId.removePrefix("${MusicService.ALBUM}/")).getOrNull()?.songs
                        }
                    parentId.startsWith("${MusicService.YOUTUBE_PLAYLIST}/") ->
                        withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) {
                            YouTube.playlist(parentId.removePrefix("${MusicService.YOUTUBE_PLAYLIST}/")).getOrNull()
                                ?.songs
                                ?.take(100)
                        }
                    else -> null
                }
            } catch (e: Exception) {
                reportException(e)
                LogBuffer.log("목록 받기 실패: $parentId, ${e.message}")
                null
            }
        val filtered =
            songs
                ?.filterExplicit(context.dataStore.get(HideExplicitKey, false))
                ?.filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                ?.distinctBy { it.id }
        LogBuffer.log("목록 받기: $parentId, ${SystemClock.elapsedRealtime() - start}ms, ${filtered?.size ?: -1}곡")
        return filtered?.takeIf { it.isNotEmpty() }
    }

    private suspend fun loadLibrarySongs(): List<SongItem>? =
        withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) {
            YouTube.library("FEmusic_liked_videos").completed().getOrNull()
                ?.items
                ?.filterIsInstance<SongItem>()
        }

    /**
     * 좋아요 목록. 화면 표시: 서버 LM 목록을 그대로 보여주되, 차에서 명시적으로 해제한 곡(DB 에 liked=false)만 제외.
     *
     * 중요: 해제곡 판단을 insert 보다 "먼저" 한다. SongItem.toMediaMetadata() 는 liked 기본값이 false 라서,
     * insert 를 먼저 하면 새 곡이 전부 liked=false 로 들어가고 필터가 그걸 다 걸러낸다(재설치 후 DB 가 비면
     * 좋아요 탭이 통째로 사라짐). 그래서 없는 곡만 liked=true 로 넣고, 기존 곡은 건드리지 않는다(차에서 해제한 곡 보존).
     * DB 조회·저장은 곡마다가 아니라 한 번에 한다(예전엔 곡마다 트랜잭션 조회를 두 번씩).
     */
    private suspend fun loadLikedSongs(): List<SongItem>? {
        val start = SystemClock.elapsedRealtime()
        val firstPage =
            withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) {
                YouTube.playlist("LM").getOrNull()
            } ?: run {
                LogBuffer.log("YouTube.playlist('LM') 실패 또는 타임아웃")
                return null
            }
        // 연속 페이지는 요청마다 시간 제한을 두고, 전체 상한에 걸려도 받은 페이지는 버리지 않는다(예전엔 전체 10초가
        // 지나면 받은 것까지 모두 버려 좋아요가 많으면 매번 실패했다).
        var budgetHit = false
        val lmSongs =
            collectPages(
                firstItems = firstPage.songs,
                firstContinuation = firstPage.songsContinuation,
                maxRequests = LIKED_MAX_CONTINUATIONS,
                budgetExceeded = {
                    (SystemClock.elapsedRealtime() - start > LIKED_LOAD_BUDGET_MS).also { if (it) budgetHit = true }
                },
            ) { continuation ->
                withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) { YouTube.playlistContinuation(continuation).getOrNull() }
                    ?.let { it.songs to it.continuation }
            }
        if (budgetHit) LogBuffer.log("LIKED: 시간 상한, ${lmSongs.size}곡까지만")
        val songs =
            lmSongs
                .filterExplicit(context.dataStore.get(HideExplicitKey, false))
                .filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
                .distinctBy { it.id }
        val existing =
            try {
                songs.map { it.id }.chunked(SQLITE_MAX_IN_ARGS).flatMap { ids -> database.getSongsByIds(ids) }
            } catch (e: Exception) {
                LogBuffer.log("LIKED DB 조회 실패: ${e.message}")
                emptyList()
            }
        val existingIds = existing.mapTo(HashSet()) { it.id }
        val unlikedIds = existing.filter { !it.song.liked }.mapTo(HashSet()) { it.id }
        val missing = songs.filter { it.id !in existingIds }
        if (missing.isNotEmpty()) {
            database.transaction {
                missing.forEach { songItem -> insert(songItem.toMediaMetadata().copy(liked = true)) }
            }
        }
        LogBuffer.log("LIKED: 서버 ${lmSongs.size}곡, 해제곡 ${unlikedIds.size}개 제외, 새로 저장 ${missing.size}곡")
        return songs.filterNot { it.id in unlikedIds }
    }

    private suspend fun loadArtistSongs(artistId: String): List<SongItem>? {
        val artistPage =
            withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) { YouTube.artist(artistId).getOrNull() }
                ?: run {
                    LogBuffer.log("YouTube.artist($artistId) 실패 또는 타임아웃")
                    return null
                }

        // 1단계: 첫 페이지에서 모든 SongItem 모으기
        val firstPageSongs = artistPage.sections.flatMap { it.items }.filterIsInstance<SongItem>()

        // 2단계: Songs 섹션의 "더보기" endpoint 로 추가 페이지 받기 (continuation 최대 2페이지)
        val songsSectionEndpoint =
            artistPage.sections
                .firstOrNull { section -> section.items.any { it is SongItem } && section.moreEndpoint != null }
                ?.moreEndpoint
        val moreSongs = mutableListOf<SongItem>()
        if (songsSectionEndpoint != null) {
            try {
                withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) {
                    val firstMorePage = YouTube.artistItems(songsSectionEndpoint).getOrNull()
                    firstMorePage?.items?.filterIsInstance<SongItem>()?.let { moreSongs.addAll(it) }
                    var continuation = firstMorePage?.continuation
                    var pageCount = 0
                    while (continuation != null && pageCount < ARTIST_MAX_CONTINUATION_PAGES) {
                        val contPage = YouTube.artistItemsContinuation(continuation).getOrNull() ?: break
                        moreSongs.addAll(contPage.items.filterIsInstance<SongItem>())
                        continuation = contPage.continuation
                        pageCount++
                    }
                }
            } catch (e: Exception) {
                LogBuffer.log("artistItems 호출 실패: ${e.message}")
                reportException(e)
            }
        }
        LogBuffer.log("아티스트($artistId) 첫 페이지 ${firstPageSongs.size}곡 + 더보기 ${moreSongs.size}곡")
        return firstPageSongs + moreSongs
    }

    /**
     * 홈 피드 섹션(필터 전). 10분 안에 받은 게 있으면 그대로, 아니면 (진행 중이면 합류해서) 새로 받는다.
     * 일부 페이지만 받은 홈은 짧게만(HOME_PARTIAL_MAX_AGE_MS) 믿는다.
     */
    private suspend fun homeSections(): List<HomePage.Section>? {
        val maxAge = HomeFeedPolicy.maxAgeMs(homeFeed.peek(HOME_FEED_KEY), HOME_MAX_AGE_MS, HOME_PARTIAL_MAX_AGE_MS)
        val age = homeFeed.ageMs(HOME_FEED_KEY)
        if (age != null && age < maxAge) LogBuffer.log("홈 캐시 사용 (${age / 1000}초 전)")
        return homeFeed.get(HOME_FEED_KEY, maxAge, ioScope) { fetchHomeSections() }?.sections
    }

    private suspend fun fetchHomeSections(): HomeSnapshot<HomePage.Section>? {
        val allSections = mutableListOf<HomePage.Section>()
        var continuation: String? = null
        var failed = false
        for (page in 0 until HOME_MAX_PAGES) {
            val homeStart = SystemClock.elapsedRealtime()
            LogBuffer.log("YouTube.home() 호출 시작 (HOME, page=$page)")
            val result =
                withTimeoutOrNull(LIST_REQUEST_TIMEOUT_MS) {
                    YouTube.home(continuation)
                        .onFailure { LogBuffer.log("YouTube.home() 실패 (HOME, page=$page): ${it.message}"); reportException(it) }
                        .getOrNull()
                } ?: run {
                    LogBuffer.log("YouTube.home() 실패 또는 타임아웃 (HOME, page=$page)")
                    null
                }
            LogBuffer.log("YouTube.home() 완료 (HOME, page=$page), ${SystemClock.elapsedRealtime() - homeStart}ms, sections=${result?.sections?.size ?: -1}")
            if (result == null) {
                failed = true
                break
            }
            allSections.addAll(result.sections)
            continuation = result.continuation
            if (continuation == null) break
        }
        // 중간 페이지가 실패·타임아웃이면 이미 있는 완전한 홈을 덮지 않는다(최대 페이지까지 받았으면 완전한 결과로 친다)
        val current = homeFeed.peek(HOME_FEED_KEY)
        if (failed && allSections.isNotEmpty()) {
            LogBuffer.log(
                "홈 일부만 받음 (섹션 ${allSections.size}개)" +
                    if (current?.complete == true) ", 이전 완전한 홈 유지" else ", 짧게만 캐시",
            )
        }
        return HomeFeedPolicy.toStore(allSections, complete = !failed, current = current)
    }

    /** 홈 섹션의 재생 가능한 곡(숨김 설정은 읽을 때 적용). */
    private fun recommendedSongs(sections: List<HomePage.Section>?): List<SongItem> =
        sections.orEmpty()
            .flatMap { it.items }
            .filterIsInstance<SongItem>()
            .filterExplicit(context.dataStore.get(HideExplicitKey, false))
            .filterVideoSongs(context.dataStore.get(HideVideoSongsKey, false))
            .distinctBy { it.id }

    /**
     * 차량 목록에서 누른 곡으로 큐를 만든다.
     * 1) 방금 화면에 보여준 목록이 있으면 그대로(네트워크·DB 없음).
     * 2) 없으면(프로세스 재시작 등) DB 에 있는 누른 곡 하나로 바로 재생을 시작하고 나머지는 받아서 앞뒤에 붙인다.
     * 3) 그것도 안 되면 목록을 받아서(같은 목록을 받는 중이면 합류) 큐를 만든다.
     */
    private suspend fun playFromSongList(
        mediaId: String,
        startPositionMs: Long,
        generation: Long,
    ): MediaItemsWithStartPosition? {
        val (parentId, songId) = BrowseQueue.splitMediaId(mediaId) ?: return null
        val start = SystemClock.elapsedRealtime()

        shownSongLists.peek(parentId)?.let { shown ->
            queueFrom(shown, songId, startPositionMs)?.let { queue ->
                logTapToQueue("목록 재사용", parentId, start, shown.size)
                return queue
            }
        }

        if (songId != MusicService.SHUFFLE_ACTION) {
            val tapped = runCatching { database.getSongById(songId) }.getOrNull()
            if (tapped != null) {
                ioScope.launch { appendRestOfList(parentId, songId, generation) }
                logTapToQueue("누른 곡 먼저", parentId, start, 1)
                return MediaItemsWithStartPosition(listOf(tapped.toMediaItem()), 0, startPositionMs)
            }
        }

        // 좋아요 셔플은 목록 전체가 필요해 예전처럼 끝까지 기다린다(로드 자체의 상한은 LIKED_LOAD_BUDGET_MS)
        val waitMs = if (parentId == LIKED_PARENT_ID) LIKED_LOAD_BUDGET_MS + LIST_REQUEST_TIMEOUT_MS else TAP_LIST_WAIT_MS
        val songs = withTimeoutOrNull(waitMs) {
            shownSongLists.get(parentId, Long.MAX_VALUE, ioScope) { loadSongList(parentId) }
        } ?: return null
        logTapToQueue("목록 새로 받음", parentId, start, songs.size)
        return queueFrom(songs, songId, startPositionMs)
            ?: MediaItemsWithStartPosition(songs.map { it.toMediaItem() }, 0, startPositionMs)
    }

    private fun queueFrom(
        songs: List<SongItem>,
        songId: String,
        startPositionMs: Long,
    ): MediaItemsWithStartPosition? {
        if (songs.isEmpty()) return null
        if (songId == MusicService.SHUFFLE_ACTION) {
            return MediaItemsWithStartPosition(songs.shuffled().map { it.toMediaItem() }, 0, C.TIME_UNSET)
        }
        val index = songs.indexOfFirst { it.id == songId }
        if (index < 0) return null
        return MediaItemsWithStartPosition(songs.map { it.toMediaItem() }, index, startPositionMs)
    }

    /** 누른 곡 하나로 시작한 큐에 목록의 나머지를 앞뒤로 붙인다. 그사이 다른 곡을 골랐거나 큐가 바뀌었으면 손대지 않는다. */
    private suspend fun appendRestOfList(
        parentId: String,
        songId: String,
        generation: Long,
    ) {
        val songs = shownSongLists.get(parentId, Long.MAX_VALUE, ioScope) { loadSongList(parentId) } ?: return
        val (before, after) = BrowseQueue.around(songs, { it.id }, songId)
        if (before.isEmpty() && after.isEmpty()) return
        val beforeItems = before.map { it.toMediaItem() }
        val afterItems = after.map { it.toMediaItem() }
        withContext(Dispatchers.Main) {
            val player = service.player
            fun isTappedOnlyQueue() = player.mediaItemCount == 1 && player.currentMediaItem?.mediaId == songId
            // 목록이 아주 빨리 왔으면 Media3 가 우리가 돌려준 한 곡짜리 큐를 아직 안 넣었을 수 있다.
            val deadline = SystemClock.elapsedRealtime() + QUEUE_APPLY_WAIT_MS
            while (!isTappedOnlyQueue() && generation == playRequestGeneration.get() && SystemClock.elapsedRealtime() < deadline) {
                delay(100)
            }
            if (generation != playRequestGeneration.get() || !isTappedOnlyQueue()) return@withContext
            if (beforeItems.isNotEmpty()) player.addMediaItems(0, beforeItems)
            if (afterItems.isNotEmpty()) player.addMediaItems(afterItems)
            // 셔플이 켜져 있으면 붙인 곡들이 셔플 순서의 무작위 위치(누른 곡 앞 포함)에 끼므로 누른 곡을 맨 앞에 두고 다시 섞는다
            service.reshuffleFromCurrent()
            LogBuffer.log("누른 곡 앞뒤로 ${beforeItems.size}+${afterItems.size}곡 붙임 ($parentId)")
            // 목록이 오기 전에 누른 곡이 이미 실패해 멈췄으면(넘길 곡이 없었음) 이제 다음 곡으로 넘긴다
            service.continueAfterQueueExtended(songId)
        }
    }

    override fun onPlayerInteractionFinished(
        session: MediaSession,
        controllerInfo: MediaSession.ControllerInfo,
        playerCommands: Player.Commands,
    ) {
        // 차량이 큐를 바꾼 직후(앱 스레드). 셔플이 켜져 있으면 누른 곡이 셔플 순서 맨 앞에 오게 다시 섞는다
        // (setMediaItems 가 셔플 순서를 무작위로 만들어 누른 곡보다 앞에 놓인 곡은 반복 꺼짐이면 재생되지 않는다).
        if (playerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM) ||
            playerCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS)
        ) {
            service.reshuffleFromCurrent()
        }
    }

    private fun logTapToQueue(
        how: String,
        parentId: String,
        startMs: Long,
        count: Int,
    ) {
        val message = "차량 곡 선택 → 큐 확정 ${SystemClock.elapsedRealtime() - startMs}ms ($how, $parentId, ${count}곡)"
        LogBuffer.log(message)
        AudioDiag.event(message)
    }

    private fun drawableUri(
        @DrawableRes id: Int,
    ) = Uri
        .Builder()
        .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
        .authority(context.resources.getResourcePackageName(id))
        .appendPath(context.resources.getResourceTypeName(id))
        .appendPath(context.resources.getResourceEntryName(id))
        .build()

    private fun browsableMediaItem(
        id: String,
        title: String,
        subtitle: String?,
        iconUri: Uri?,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_MUSIC,
    ) = MediaItem
        .Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata
                .Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setArtist(subtitle)
                .setArtworkUri(iconUri)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .setMediaType(mediaType)
                .build(),
        ).build()

    private fun Song.toMediaItem(path: String, isPlayable: Boolean = true, isBrowsable: Boolean = false): MediaItem {
        return MediaItem
            .Builder()
            .setMediaId("$path/$id")
            .setMediaMetadata(
                MediaMetadata
                    .Builder()
                    .setTitle(song.title)
                    .setSubtitle(artists.joinToString { it.name })
                    .setArtist(artists.joinToString { it.name })
                    .setArtworkUri(song.thumbnailUrl?.toUri()?.let { AlbumArtContentProvider.mapUri(it, size = browseArtSize) })
                    .setIsPlayable(isPlayable)
                    .setIsBrowsable(isBrowsable)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .build(),
            ).build()
    }

    private companion object {
        const val LIKED_PARENT_ID = "${MusicService.PLAYLIST}/${PlaylistEntity.LIKED_PLAYLIST_ID}"
        const val HOME_FEED_KEY = "home"
        const val HOME_MAX_PAGES = 4
        const val HOME_MAX_AGE_MS = 10 * 60_000L

        // 중간 페이지가 실패해 일부만 받은 홈은 이 시간만 믿고 다음 진입 때 다시 받는다
        const val HOME_PARTIAL_MAX_AGE_MS = 60_000L

        // 차량 목록은 뒤로 가기·재진입마다 다시 요청된다. 그 사이 서버 변경은 이 시간만큼 늦게 보인다.
        const val BROWSE_LIST_MAX_AGE_MS = 3 * 60_000L
        const val LIST_REQUEST_TIMEOUT_MS = 10_000L
        const val TAP_LIST_WAIT_MS = 15_000L
        const val QUEUE_APPLY_WAIT_MS = 3_000L
        const val ARTIST_MAX_CONTINUATION_PAGES = 2

        // 좋아요(LM) 연속 페이지 상한(예전 completed() 와 같음)과 전체 로드 시간 상한. 상한에 걸려도 받은 만큼은 캐시한다.
        const val LIKED_MAX_CONTINUATIONS = 50
        const val LIKED_LOAD_BUDGET_MS = 60_000L

        // SQLite 바인드 변수 한도(999)보다 작게 나눠 IN (...) 조회
        const val SQLITE_MAX_IN_ARGS = 900
        const val MEDIA_ART_SIZE_HINT_KEY = "android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS"
    }
}