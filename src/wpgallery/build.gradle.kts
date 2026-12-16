import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "写真合集"
    versionCode = 5
    contentWarning = ContentWarning.NSFW

    source {
        name = "HotGirl.asia"
        lang = "all"
        baseUrl = "https://hotgirl.asia"
    }

    source {
        name = "XiuRen.biz"
        lang = "zh"
        baseUrl = "https://xiuren.biz"
    }

    source {
        name = "NudeBird"
        lang = "all"
        baseUrl = "https://nudebird.biz"
    }
}
