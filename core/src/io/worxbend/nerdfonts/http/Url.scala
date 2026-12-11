package io.worxbend.nerdfonts.http

/**
 * A URL as text. Deliberately unvalidated: every URL in this application is assembled from a base (the GitHub
 * release page or API, or the test-only `NERD_FONTS_INSTALLER_BASE_URL` override) plus percent-escaped
 * segments, so a malformed one is reported by the adapter as `HttpError.Transport` rather than being a case
 * callers handle. The type exists to stop arbitrary strings from being passed where a URL is expected.
 */
opaque type Url = String

object Url:
  /**
   * Wraps `value` unchecked (see the type's doc); a malformed URL surfaces as `HttpError.Transport` at
   * request time.
   */
  def apply(value: String): Url = value

  extension (url: Url)
    /** The URL text, for requests and messages. */
    def value: String = url
