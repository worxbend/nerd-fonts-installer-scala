package io.worxbend.nerdfonts.cli

import io.worxbend.nerdfonts.environment.Environment

import zio.UIO

/** Shared reading rules for environment variables at the CLI boundary. */
private[cli] object EnvironmentValues:
  /** The trimmed value of `name`; a blank value counts as unset. */
  def nonBlankVariable(env: Environment, name: String): UIO[Option[String]] =
    env.variable(name).map(_.map(_.trim).filter(_.nonEmpty))
