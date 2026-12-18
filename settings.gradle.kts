pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "AutoInfo"
include(":app")
include(":obdexplorer")
include(":dashcam")
include(":viajes")
include(":minicat")
include(":ayudante")
include(":casacam")
include(":canlector")
