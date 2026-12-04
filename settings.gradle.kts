pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "ComposeArchitecture"
include(":app", ":core:foundation", ":core:session", ":core:jobs", ":core:network", ":core:telemetry", ":core:config", ":core:location", ":core:security", ":domain", ":ui-kit", ":data", ":feature:settings", ":feature:tracking")
