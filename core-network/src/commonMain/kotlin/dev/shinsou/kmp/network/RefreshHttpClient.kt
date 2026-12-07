package dev.shinsou.kmp.network

import io.ktor.client.HttpClient

/**
 * The client of the sync session's refresh request (ADR-0015 §11.15.4): it never repeats a request by itself (no automatic retry on a failed connection) and
 * never follows a redirect, so one send of the refresh state machine is exactly one POST on the wire. Every other request uses [createPlatformHttpClient].
 */
public expect fun createRefreshHttpClient(): HttpClient
