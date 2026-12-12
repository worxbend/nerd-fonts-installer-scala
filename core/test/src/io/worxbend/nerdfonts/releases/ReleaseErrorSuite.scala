package io.worxbend.nerdfonts.releases

import io.worxbend.nerdfonts.TerminalSafe
import io.worxbend.nerdfonts.TestValues.tag
import io.worxbend.nerdfonts.http.HttpError

import zio.test.Spec
import zio.test.TestEnvironment
import zio.test.ZIOSpecDefault
import zio.test.assertTrue

/** `ReleaseError.render` defence in depth: decoder text is sanitised even before the CLI sanitises the line. */
object ReleaseErrorSuite extends ZIOSpecDefault:
  override def spec: Spec[TestEnvironment, Any] = suite("ReleaseError")(
    test("a Decode message has its control characters replaced with ?"):
      assertTrue(ReleaseError.Decode("got '\u001b'").render == "decode Nerd Fonts releases: got '?'")
    ,
    test("an Http cause keeps its wording under the whole-line sanitise"):
      assertTrue(ReleaseError.Http(HttpError.Status(404)).render == "list Nerd Fonts releases: 404 Not Found")
    ,
    test("a NotFound tag is quoted with escapes and leaves no raw control characters"):
      val hostile  = tag("v1\"\\a\u001b\nb\u007fc\u009fd")
      val rendered = ReleaseError.NotFound(hostile).render
      assertTrue(
        ReleaseError.NotFound(tag("v3.4.0")).render == """nerd fonts release "v3.4.0" was not found""",
        rendered == """nerd fonts release "v1\"\\a\x1b\nb\x7fc\x9fd" was not found""",
        !rendered.exists(TerminalSafe.isControl),
      ),
  )
