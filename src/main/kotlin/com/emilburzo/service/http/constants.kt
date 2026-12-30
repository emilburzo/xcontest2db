package com.emilburzo.service.http

val BROWSERLESS_URL: String = System.getenv("BROWSERLESS_URL") ?: "http://192.168.0.4:7094/content"

const val FREE_PROXY_LIST_URL = "https://free-proxy-list.net/"

/** For each step of trying a proxy: loading the page, then waiting for its content. */
const val PROXY_TRY_TIMEOUT_MS = 25_000

/** In place of a proxy: no proxy at all, not even the one the content service is configured with. */
const val DIRECT = "direct"
