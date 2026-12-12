package io.worxbend.nerdfonts.environment

import zio.IO
import zio.UIO
import zio.ZIO

/** Shared `Environment` test doubles for cases `Environment.fixed` cannot represent. */
private[nerdfonts] object TestEnvironments:
  def failingHome(error: PathError, cwd: os.Path): Environment = new Environment:
    def variable(name: String): UIO[Option[String]]     = ZIO.none
    def property(name: String): UIO[Option[String]]     = ZIO.none
    def homeDirectory: IO[PathError, Option[os.Path]]   = ZIO.fail(error)
    def workingDirectory: IO[EnvironmentError, os.Path] = ZIO.succeed(cwd)
