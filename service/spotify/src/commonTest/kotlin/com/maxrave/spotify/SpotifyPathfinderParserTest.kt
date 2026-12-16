package com.maxrave.spotify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpotifyPathfinderParserTest {
    @Test
    fun parsesFlattenedLibraryV3AndFiltersNonMusicEntries() {
        val sample =
            """
            {
              "data": {
                "me": {
                  "libraryV3": {
                    "totalCount": 5,
                    "items": [
                      {
                        "item": {
                          "__typename": "LibraryPseudoPlaylistResponseWrapper",
                          "_uri": "spotify:user:u:collection",
                          "data": {
                            "__typename": "PseudoPlaylist",
                            "name": "Liked Songs",
                            "uri": "spotify:user:u:collection",
                            "count": 212
                          }
                        }
                      },
                      {
                        "item": {
                          "__typename": "PlaylistResponseWrapper",
                          "_uri": "spotify:playlist:W5qtPXQ3",
                          "data": {
                            "__typename": "Playlist",
                            "uri": "spotify:playlist:W5qtPXQ3",
                            "name": "vibes w dylan",
                            "ownerV2": { "data": { "name": "Dy1an" } },
                            "images": { "items": [{ "sources": [{ "url": "https://i.scdn.co/pl.jpg" }] }] }
                          }
                        }
                      },
                      {
                        "item": {
                          "__typename": "AlbumResponseWrapper",
                          "_uri": "spotify:album:6N9PS4QXF1D0OWPk0Sxtb4",
                          "data": {
                            "__typename": "Album",
                            "uri": "spotify:album:6N9PS4QXF1D0OWPk0Sxtb4",
                            "name": "Whenever You Need Somebody",
                            "artists": { "items": [{ "profile": { "name": "Rick Astley" } }] },
                            "coverArt": { "sources": [{ "url": "https://i.scdn.co/alb.jpg" }] }
                          }
                        }
                      },
                      {
                        "item": {
                          "__typename": "ArtistResponseWrapper",
                          "_uri": "spotify:artist:123",
                          "data": { "__typename": "Artist", "uri": "spotify:artist:123" }
                        }
                      },
                      {
                        "item": {
                          "__typename": "PlaylistResponseWrapper",
                          "_uri": "spotify:playlist:deleted",
                          "data": { "__typename": "NotFound" }
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent()

        val page = SpotifyPathfinder.parseLibraryV3Page(sample)
        assertEquals(5, page.totalCount)
        assertEquals(5, page.rawItemCount)
        assertEquals(3, page.entries.size)
        assertEquals(PathfinderLibraryEntryKind.LIKED_SONGS, page.entries[0].kind)
        assertEquals(212, page.entries[0].trackCount)
        assertEquals(PathfinderLibraryEntryKind.PLAYLIST, page.entries[1].kind)
        assertEquals("W5qtPXQ3", page.entries[1].id)
        assertEquals("vibes w dylan", page.entries[1].title)
        assertEquals("Dy1an", page.entries[1].subtitle)
        assertEquals("https://i.scdn.co/pl.jpg", page.entries[1].thumbnailUrl)
        assertEquals(PathfinderLibraryEntryKind.ALBUM, page.entries[2].kind)
        assertEquals("Rick Astley", page.entries[2].subtitle)
    }

    @Test
    fun parsesFetchLibraryTracksAndPlaylistTracksAndSkipsLocal() {
        val likedJson =
            """
            {
              "data": {
                "me": {
                  "library": {
                    "tracks": {
                      "totalCount": 212,
                      "items": [
                        {
                          "track": {
                            "_uri": "spotify:track:abc",
                            "data": {
                              "__typename": "Track",
                              "name": "Team",
                              "duration": { "totalMilliseconds": 193058 },
                              "artists": { "items": [{ "profile": { "name": "Lorde" } }] },
                              "albumOfTrack": { "coverArt": { "sources": [{ "url": "https://i.scdn.co/t.jpg" }] } }
                            }
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent()

        val liked = SpotifyPathfinder.parseLibraryTracksPage(likedJson)
        assertEquals(212, liked.totalCount)
        assertEquals(1, liked.tracks.size)
        assertEquals("Team", liked.tracks[0].title)
        assertEquals(listOf("Lorde"), liked.tracks[0].artists)
        assertEquals(193058L, liked.tracks[0].durationMs)

        val plJson =
            """
            {
              "data": {
                "playlistV2": {
                  "name": "vibes w dylan",
                  "images": { "items": [{ "sources": [{ "url": "https://i.scdn.co/cover.jpg" }] }] },
                  "content": {
                    "totalCount": 2,
                    "items": [
                      {
                        "itemV2": {
                          "data": {
                            "__typename": "Track",
                            "uri": "spotify:track:1",
                            "name": "REPEAT IT (with Gunna)",
                            "trackDuration": { "totalMilliseconds": 190000 },
                            "artists": { "items": [{ "profile": { "name": "Lil Tecca" } }, { "profile": { "name": "Gunna" } }] }
                          }
                        }
                      },
                      {
                        "itemV2": {
                          "data": {
                            "__typename": "LocalTrack",
                            "uri": "spotify:local:x:y:z:123",
                            "name": "Local File"
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent()

        val pl = SpotifyPathfinder.parsePlaylistPage(plJson)
        assertEquals("vibes w dylan", pl.title)
        assertEquals(2, pl.totalCount)
        assertEquals(2, pl.rawItemCount)
        assertEquals(1, pl.tracks.size)
        assertEquals(listOf("Lil Tecca", "Gunna"), pl.tracks[0].artists)
        assertEquals(190000L, pl.tracks[0].durationMs)
    }

    @Test
    fun extractsPersistedQueryHashesFromWebPlayerBundle() {
        val fakeJs =
            """
            a("libraryV3","query","aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
            b("fetchPlaylist","query","bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb");
            """.trimIndent()
        val hashes = SpotifyPathfinder.extractPersistedQueryHashes(fakeJs)
        assertEquals("a".repeat(64), hashes[SpotifyPathfinder.OP_LIBRARY_V3])
        assertEquals("b".repeat(64), hashes[SpotifyPathfinder.OP_FETCH_PLAYLIST])
        assertTrue(SpotifyPathfinder.isPersistedQueryNotFound("""{"errors":[{"message":"PersistedQueryNotFound"}]}"""))
        assertFalse(SpotifyPathfinder.isPersistedQueryNotFound("""{"data":{"me":{}}}"""))
    }
}
