package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.response.AccountSwitcherEndpointResponse
import com.maxrave.kotlinytmusicscraper.models.response.toListAccountInfo
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class AccountSwitcherEndpointResponseTest {
    private val json =
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }

    @Test
    fun parsesActionsOnlyResponseWithRunsText() {
        val raw =
            """
            {
              "code": "SUCCESS",
              "data": {
                "actions": [
                  {
                    "getMultiPageMenuAction": {
                      "menu": {
                        "multiPageMenuRenderer": {
                          "sections": [
                            {
                              "accountSectionListRenderer": {
                                "contents": [
                                  {
                                    "accountItemSectionRenderer": {
                                      "contents": [
                                        {
                                          "accountItem": {
                                            "accountName": { "runs": [{ "text": "henry reyner" }] },
                                            "channelHandle": { "runs": [{ "text": "@henryreyner-c6p" }] },
                                            "accountByline": { "runs": [{ "text": "No subscribers" }] },
                                            "serviceEndpoint": {
                                              "selectActiveIdentityEndpoint": {
                                                "supportedTokens": [
                                                  { "accountSigninToken": { "signinUrl": "/signin?action_handle_signin=true&authuser=0&next=%2F" } },
                                                  { "accountStateToken": { "hasChannel": true, "isMerged": true, "obfuscatedGaiaId": "110561829168161003947" } }
                                                ]
                                              }
                                            }
                                          }
                                        }
                                      ]
                                    }
                                  }
                                ]
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()

        val response = json.decodeFromString<AccountSwitcherEndpointResponse>(raw)
        val accounts = response.toListAccountInfo()
        assertEquals(1, accounts.size)
        assertEquals("henry reyner", accounts[0].name)
        assertEquals("@henryreyner-c6p", accounts[0].email)
        assertEquals(0, accounts[0].authUser)
    }

    @Test
    fun collectsAllSectionsAndDeduplicatesAcrossContentsAndActions() {
        val accountItemJson =
            """
            {
              "accountItem": {
                "onBehalfOfParameter": "page-1",
                "accountName": { "simpleText": "Primary" },
                "channelHandle": { "simpleText": "@primary" },
                "serviceEndpoint": {
                  "selectActiveIdentityEndpoint": {
                    "supportedTokens": [
                      { "accountSigninToken": { "signinUrl": "/signin?action_handle_signin=true&authuser=1" } }
                    ]
                  }
                }
              }
            }
            """.trimIndent()
        val brandItemJson =
            """
            {
              "accountItem": {
                "onBehalfOfParameter": "page-2",
                "accountName": { "runs": [{ "text": "Brand" }] },
                "channelHandle": { "runs": [{ "text": "@brand" }] }
              }
            }
            """.trimIndent()
        val raw =
            """
            {
              "code": "SUCCESS",
              "data": {
                "contents": [
                  {
                    "accountSectionListRenderer": {
                      "contents": [
                        { "accountItemSectionRenderer": { "contents": [$accountItemJson] } }
                      ]
                    }
                  }
                ],
                "actions": [
                  {
                    "getMultiPageMenuAction": {
                      "menu": {
                        "multiPageMenuRenderer": {
                          "sections": [
                            {
                              "accountSectionListRenderer": {
                                "contents": [
                                  { "accountItemSectionRenderer": { "contents": [$accountItemJson] } },
                                  { "accountItemSectionRenderer": { "contents": [$brandItemJson] } }
                                ]
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()

        val accounts = json.decodeFromString<AccountSwitcherEndpointResponse>(raw).toListAccountInfo()
        assertEquals(2, accounts.size)
        assertEquals("Primary", accounts[0].name)
        assertEquals(1, accounts[0].authUser)
        assertEquals("Brand", accounts[1].name)
        assertEquals("page-2", accounts[1].pageId)
    }
}
