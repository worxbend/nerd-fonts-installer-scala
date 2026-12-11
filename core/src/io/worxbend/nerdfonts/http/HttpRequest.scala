package io.worxbend.nerdfonts.http

/**
 * A GET request: the URL plus any headers beyond the adapter's defaults. A caller header replaces an adapter
 * default of the same name, compared case-insensitively.
 */
final case class HttpRequest(url: Url, headers: Map[String, String] = Map.empty)

object HttpRequest:
  /**
   * The product identity string: the one place it is spelled, so `ZioHttpClient.headersFor`'s default and any
   * caller that sends it explicitly (`GitHubReleaseCatalogue`, which the Accept header sits next to) cannot
   * drift. It stays apart from `ConfigLocations.appName` (the config-file stem) and the CLI's version and usage
   * text, which are separate contracts.
   */
  val userAgent: String = "nerd-fonts-installer"
