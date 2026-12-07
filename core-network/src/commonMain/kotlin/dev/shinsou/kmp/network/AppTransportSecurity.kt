package dev.shinsou.kmp.network

/**
 * True where the platform's own HTTP stack refuses plain HTTP to a qualified host name: iOS App
 * Transport Security, which the app opens only with `NSAllowsLocalNetworking` (ADR-0014 §5.1).
 */
internal expect val platformEnforcesAppTransportSecurity: Boolean
