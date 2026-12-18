import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "爱妹子"
    versionCode = 10
    contentWarning = ContentWarning.NSFW

    source {
        lang = "all"
        baseUrl = "https://meizice.top"
    }
}
