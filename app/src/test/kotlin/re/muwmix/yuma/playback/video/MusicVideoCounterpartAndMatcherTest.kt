/*
 * YumaPlayer (2026) | Unit tests for Metrolist-adapted counterpart & video matcher
 */

package re.muwmix.yuma.playback.video

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import re.muwmix.yuma.innertube.models.Artist
import re.muwmix.yuma.innertube.models.SongItem
import re.muwmix.yuma.innertube.musicvideo.CounterpartPositionMap
import re.muwmix.yuma.innertube.musicvideo.CounterpartSegment
import re.muwmix.yuma.innertube.musicvideo.parseMusicVideoCounterpart

class MusicVideoCounterpartAndMatcherTest {
    @Test
    fun `CounterpartPositionMap maps song timestamp to OMV timestamp and back`() {
        val map =
            CounterpartPositionMap(
                listOf(
                    CounterpartSegment(sourceStartMs = 0L, targetStartMs = 25_000L, durationMs = 200_000L),
                ),
            )
        assertEquals(65_000L, map.mapPosition(40_000L))
        assertEquals(40_000L, map.reversed().mapPosition(65_000L))
    }

    @Test
    fun `parseMusicVideoCounterpart extracts OMV id and segmentMap from next response`() {
        val raw =
            """
            {
              "contents": {
                "playlistPanelVideoWrapperRenderer": {
                  "primaryRenderer": {
                    "playlistPanelVideoRenderer": { "videoId": "ATV_SONG_1" }
                  },
                  "counterpart": [
                    {
                      "counterpartRenderer": {
                        "playlistPanelVideoRenderer": {
                          "videoId": "OMV_VID_2",
                          "navigationEndpoint": {
                            "watchEndpoint": {
                              "watchEndpointMusicSupportedConfigs": {
                                "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_OMV" }
                              }
                            }
                          }
                        }
                      },
                      "segmentMap": {
                        "segment": [
                          {
                            "primaryVideoStartTimeMilliseconds": "0",
                            "counterpartVideoStartTimeMilliseconds": "15000",
                            "durationMilliseconds": "180000"
                          }
                        ]
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent()
        val parsed = parseMusicVideoCounterpart(Json.parseToJsonElement(raw).jsonObject, "ATV_SONG_1")
        assertNotNull(parsed)
        assertEquals("OMV_VID_2", parsed!!.targetVideoId)
        assertEquals("MUSIC_VIDEO_TYPE_OMV", parsed.targetMusicVideoType)
        assertEquals(45_000L, parsed.positionMap!!.mapPosition(30_000L))
    }

    @Test
    fun `MusicVideoMatcher disqualifies covers remixes slowed and picks official video`() {
        val official =
            SongItem(
                id = "omv123",
                title = "Hai Rama (Official Music Video)",
                artists = listOf(Artist("A. R. Rahman", null)),
                duration = 407,
                thumbnail = "",
            )
        val remix =
            SongItem(
                id = "rmx999",
                title = "Hai Rama (Slowed + Reverb Remix)",
                artists = listOf(Artist("DJ Random", null)),
                duration = 420,
                thumbnail = "",
            )
        val match =
            MusicVideoMatcher.findBestMatch(
                trackTitle = "Hai Rama",
                trackArtists = listOf("A. R. Rahman", "Hariharan"),
                trackDurationSec = 407,
                candidates = listOf(remix, official),
            )
        assertNotNull(match)
        assertEquals("omv123", match!!.id)
        assertTrue(MusicVideoMatcher.isDisqualifiedVariant("Hai Rama", "Hai Rama Piano Cover"))
        assertFalse(MusicVideoMatcher.isDisqualifiedVariant("Hai Rama", "Hai Rama (Official Video)"))
    }

    @Test
    fun `MusicVideoMatcher returns null when only disqualified variants exist`() {
        val karaoke =
            SongItem(
                id = "kar1",
                title = "Hai Rama Karaoke Instrumental",
                artists = listOf(Artist("Karaoke Hub", null)),
                duration = 400,
                thumbnail = "",
            )
        val match =
            MusicVideoMatcher.findBestMatch(
                trackTitle = "Hai Rama",
                trackArtists = listOf("A. R. Rahman"),
                trackDurationSec = 407,
                candidates = listOf(karaoke),
            )
        assertNull(match)
    }
}
