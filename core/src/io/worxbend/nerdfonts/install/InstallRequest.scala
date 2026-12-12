package io.worxbend.nerdfonts.install

import io.worxbend.nerdfonts.fonts.DryRun
import io.worxbend.nerdfonts.fonts.FamilyName
import io.worxbend.nerdfonts.fonts.InstallConfig
import io.worxbend.nerdfonts.fonts.RefreshFontCache
import io.worxbend.nerdfonts.fonts.ReleaseSelector

/**
 * Everything the engine needs for one run.
 *
 * `root` is already absolute: the caller expands `~` through `PathExpander` before building the request, so
 * the engine never sees a `DestinationPath` and never consults the environment. Families are already
 * validated `FamilyName`s, which is what makes `root / family` and the download URL safe to build. Non-empty
 * and duplicate-free families are guaranteed only when they come from `InstallConfig.validated` or
 * `InstallConfig.fromValidated`.
 */
final case class InstallRequest(
    selector: ReleaseSelector,
    root: os.Path,
    families: Vector[FamilyName],
    refreshFontCache: RefreshFontCache,
    dryRun: DryRun,
)

object InstallRequest:
  /**
   * Builds a run request from an already-validated config once the caller has expanded `config.destination`
   * into `root`, keeping the boundary between unexpanded configuration and absolute engine paths explicit.
   */
  def fromConfig(config: InstallConfig, root: os.Path, dryRun: DryRun = DryRun.Disabled): InstallRequest =
    InstallRequest(
      selector = config.selector,
      root = root,
      families = config.families,
      refreshFontCache = config.refreshFontCache,
      dryRun = dryRun,
    )
