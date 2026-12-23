// Google's own copy of Maven Central comes first: the main server turns away GitHub's shared build machines
// ("429 Too Many Requests") often enough to fail builds. Whatever the copy lacks still comes from the original.
pluginManagement { repositories { google(); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); maven("https://maven-central.storage-download.googleapis.com/maven2/"); mavenCentral() } }
rootProject.name = "Graden"
include(":app")
