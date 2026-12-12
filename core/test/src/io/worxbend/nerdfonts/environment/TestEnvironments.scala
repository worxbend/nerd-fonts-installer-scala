package io.worxbend.nerdfonts.environment

/** Shared `Environment` test doubles for cases `Environment.fixed` cannot represent. */
private[nerdfonts] object TestEnvironments:
  def failingHome(error: PathError, cwd: os.Path): Environment =
    Environment.fixed(workingDirectory = Right(cwd)).withHomeDirectory(Left(error))
