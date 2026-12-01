pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "AUTOPILOT"

include(":app")
include(":core:common")
include(":design-system")
include(":drone:protocol-api")
include(":native:core")
include(":drone:protocols")
include(":flight:control")
include(":video")
include(":vision")
include(":vision-benchmark")
include(":pt-converter")
