package org.goldenport.cncf.testutil

import java.nio.file.Path
import org.goldenport.cncf.config.RuntimeConfig

/*
 * @since   Dec. 1, 2026
 * @version Dec. 1, 2026
 */
object RuntimeTestHomeFixture {
  def arguments(home: Path): Array[String] =
    Array(
      s"--${RuntimeConfig.TEST_HOME_MODE_KEY}=isolated",
      s"--${RuntimeConfig.TEST_HOME_PATH_KEY}=${home.toAbsolutePath.normalize}",
      s"--${RuntimeConfig.TEST_HOME_INHERIT_RUNTIME_KEY}=false",
      s"--${RuntimeConfig.TEST_HOME_INHERIT_REPOSITORIES_KEY}=false",
      s"--${RuntimeConfig.TEST_HOME_INHERIT_CREDENTIALS_KEY}=false",
      s"--${RuntimeConfig.TEST_HOME_INHERIT_LOCAL_DATA_KEY}=false"
    )
}
