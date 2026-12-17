/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlTable
import net.peanuuutz.tomlkt.TomlLiteral
import io.github.rwpp.game.units.MovementType
import io.github.rwpp.net.ConnectionFailureReason
import java.text.MessageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * i18n bundle 在运行时才被解析，TOML 非法（如点分键路径冲突）会导致 App 启动即闪退，
 * 且编译期无任何校验。本测试用与 [io.github.rwpp.impl.BaseGameI18nResolverImpl]
 * 相同的解析方式实跑两个 bundle，把这类错误挡在编译期。
 */
class BundleParseTest {

    private val bundleDir = File("src/commonMain/composeResources/files")
    private val bundleNames = listOf("bundle_zh.toml", "bundle_en.toml")

    @Test
    fun shopCheckoutKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val shop = Toml.parseToTomlTable(File(bundleDir, name).readText())["shop"] as TomlTable
            listOf("equipNow", "equipFailed", "later", "equipped", "unequip").forEach { key ->
                assertTrue((shop[key] as? TomlLiteral)?.content?.isNotBlank() == true, "$name: missing shop.$key")
            }
        }
    }

    @Test
    fun unitPickerHasLabelsForAllMovementTypesAndActions() {
        val keys = MovementType.entries.map { it.name } + listOf(
            "hint", "loading", "search", "clearSearch", "categories", "all", "selectedOnly", "selectAll", "selectMatches",
            "deselect", "selected", "clear", "undo", "empty", "noMatches", "noSelection", "reset",
        )
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val room = (root["multiplayer"] as TomlTable)["room"] as TomlTable
            val picker = assertNotNull(room["unitPicker"] as? TomlTable)
            keys.forEach { key ->
                val text = assertNotNull(picker[key] as? TomlLiteral, "$name: missing unitPicker.$key")
                assertTrue(text.content.isNotBlank())
                if (key == "selected") assertTrue(MessageFormat.format(text.content, "19").contains("19"))
            }
        }
    }

    @Test
    fun savedGamesManagementKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val saves = assertNotNull(root["saves"] as? TomlTable)
            listOf("tab", "title", "hint", "search", "newestFirst", "oldestFirst", "import", "load", "loadFailed", "internalStorage",
                "rename", "delete", "name", "empty", "emptyFiltered", "deleteConfirm").forEach { key ->
                assertTrue((saves[key] as? TomlLiteral)?.content?.isNotBlank() == true, "$name: missing saves.$key")
            }
        }
    }

    @Test
    fun desktopStartupStageKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val startup = assertNotNull(root["startup"] as? TomlTable, "$name: missing startup table")
            listOf("cache", "graphics", "audio", "interface", "engine").forEach { key ->
                assertTrue((startup[key] as? TomlLiteral)?.content?.isNotBlank() == true, "$name: missing startup.$key")
            }
        }
    }

    @Test
    fun accountCenterKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val account = Toml.parseToTomlTable(File(bundleDir, name).readText())["account"] as TomlTable
            listOf("centerTitle", "securitySection", "profilePageHint", "pointsPageHint",
                "privacyPageHint", "securityPageHint").forEach { key ->
                assertTrue((account[key] as? TomlLiteral)?.content?.isNotBlank() == true, "$name: missing account.$key")
            }
        }
    }

    @Test
    fun connectionFailureKeysExistAndFormatInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val errors = root["connectionError"] as TomlTable
            fun checkText(table: TomlTable, key: String) {
                val literal = assertNotNull(table[key] as? TomlLiteral, "$name: missing connectionError text $key")
                val formatted = MessageFormat.format(literal.content, "example.org", "5123", "7000")
                assertTrue(formatted.isNotBlank(), "$name: empty connectionError text $key")
                assertTrue(!Regex("\\{[0-9]+}").containsMatchIn(formatted), "$name: unformatted argument in $key")
            }
            listOf("details", "showDetails", "hideDetails", "reasonLabel", "suggestionLabel", "ok", "context", "timeoutTarget").forEach {
                checkText(errors, it)
            }
            ConnectionFailureReason.entries.forEach { reason ->
                val table = assertNotNull(errors[reason.key] as? TomlTable, "$name: missing ${reason.key}")
                listOf("title", "explanation", "suggestion").forEach { checkText(table, it) }
            }
        }
    }

    @Test
    fun joinTimeoutKeyExistsInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val multiplayer = root["multiplayer"] as TomlTable
            assertTrue(multiplayer.containsKey("joinConnectTimeout"), "joinConnectTimeout missing in $name")
        }
    }

    @Test
    fun matchStartRecoveryKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val room = (root["multiplayer"] as TomlTable)["room"] as TomlTable
            listOf("startMapLoadFailed", "startPrepareFailed", "startMemoryExhausted", "startLoading").forEach {
                assertTrue(room.containsKey(it), "multiplayer.room.$it missing in $name")
            }
        }
    }

    @Test
    fun backgroundConnectionKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val settings = root["settings"] as TomlTable
            listOf("backgroundConnection", "backgroundConnectionAllowed", "backgroundConnectionRestricted",
                "backgroundConnectionHint", "backgroundConnectionOpenSettings", "backgroundConnectionSettingsFailed",
                "backgroundConnectionNotifications", "backgroundConnectionNotificationsAllowed",
                "backgroundConnectionNotificationsDenied", "backgroundConnectionChannelDisabled",
                "backgroundConnectionNotificationsHint", "backgroundConnectionRequestNotifications",
                "backgroundConnectionNotificationSettings", "backgroundConnectionBattery", "backgroundConnectionRequestBattery",
                "backgroundConnectionEntryHint", "backgroundConnectionSummary", "backgroundConnectionGranted",
                "backgroundConnectionNotGranted", "backgroundConnectionEnable", "backgroundConnectionManage",
                "backgroundConnectionManualHint", "backgroundConnectionManualStatus")
                .forEach { key -> assertTrue(settings.containsKey(key), "settings.$key missing in $name") }
            val android = root["android"] as TomlTable
            listOf("keepAliveTitle", "keepAliveText").forEach { key ->
                assertTrue(android.containsKey(key), "android.$key missing in $name")
            }
        }
    }

    @Test
    fun tRoomHostKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val multiplayer = Toml.parseToTomlTable(File(bundleDir, name).readText())["multiplayer"] as TomlTable
            listOf("hostPrefixQ", "hostPrefixR", "hostPrefixT", "roomManualPublishHint").forEach { key ->
                assertTrue(multiplayer.containsKey(key), "multiplayer.$key missing in $name")
            }
        }
    }

    @Test
    fun desktopStartupFailureKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val mod = Toml.parseToTomlTable(File(bundleDir, name).readText())["mod"] as TomlTable
            listOf("startupFailed", "startupFailedDetail").forEach { key ->
                assertTrue(mod.containsKey(key), "mod.$key missing in $name")
            }
        }
    }

    @Test
    fun listDetectorKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val room = (root["multiplayer"] as TomlTable)["room"] as TomlTable
            listOf("listDetectorTitle", "listDetectorDescription", "listDetectorKick", "listDetectorHostOnly")
                .forEach { key -> assertTrue(room.containsKey(key), "multiplayer.room.$key missing in $name") }
        }
    }

    @Test
    fun roomListKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val roomList = (root["multiplayer"] as TomlTable)["roomList"] as TomlTable
            listOf(
                "unnamedRoom", "mapNotProvided", "modCount", "currentPlayers",
                "statusUnavailable", "statusInGame", "statusUnknown",
                "loadingBadge", "loadingTitle", "loadingHintConnect", "loadingHintPreview",
                "loadingHintModSync", "loadingHintFilter", "loadingHintShortcut", "loadingHintHost",
                "retry",
            ).forEach { key ->
                assertTrue(
                    (roomList[key] as? TomlLiteral)?.content?.isNotBlank() == true,
                    "multiplayer.roomList.$key missing in $name",
                )
            }
        }
    }

    @Test
    fun mainMenuBrowserKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val browser = Toml.parseToTomlTable(File(bundleDir, name).readText())["browser"] as TomlTable
            listOf("resourceBrowser", "esportsSite").forEach {
                assertTrue(browser.containsKey(it), "browser.$it missing in $name")
            }
        }
    }

    @Test
    fun browserUploadKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val browser = Toml.parseToTomlTable(File(bundleDir, name).readText())["browser"] as TomlTable
            listOf("uploadSourceTitle", "uploadSourceHint", "uploadFiles", "uploadMods", "uploadModsTitle",
                "uploadModsHint", "uploadPreparing", "uploadNoMods", "uploadSwitchToFiles", "uploadSelected",
                "defaultUploadSource", "uploadAsk", "filePickerUnavailable").forEach {
                assertTrue(browser.containsKey(it), "browser.$it missing in $name")
            }
        }
    }

    @Test
    fun browserResourceDownloadKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val browser = Toml.parseToTomlTable(File(bundleDir, name).readText())["browser"] as TomlTable
            listOf("zipTypeTitle", "zipTypeHint", "zipMapPack", "zipMod", "zipModTitle", "zipModHint",
                "zipCompleteMod", "zipModCollection", "modCollectionUnsupportedTitle", "modCollectionUnsupportedHint",
                "mapInstallTitle", "mapInstallConfirm", "mapPackInstallConfirm", "mapPackDownloadInstall",
                "mapDownloading", "mapInstalling", "mapInstalled", "mapInstalledHint", "mapPackInstalledHint",
                "mapDownloadFailed", "installErrorNoMaps", "installErrorUnsafeArchive", "installErrorArchiveTooLarge",
                "installErrorInvalidMap", "mapThumbnailInstallTitle", "mapThumbnailInstallConfirm", "mapThumbnailDownloading",
                "mapThumbnailInstalling", "mapThumbnailInstalled", "mapThumbnailInstalledHint", "mapThumbnailDownloadFailed").forEach {
                assertTrue(browser.containsKey(it), "browser.$it missing in $name")
            }
        }
    }

    @Test
    fun bundlesAreValidToml() {
        bundleNames.forEach { name ->
            val file = File(bundleDir, name)
            assertTrue(file.exists(), "bundle not found: ${file.absolutePath}")
            // 非法即抛异常，测试随之失败
            Toml.parseToTomlTable(file.readText())
        }
    }

    @Test
    fun modSyncKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val modSync = table["modSync"] as? TomlTable
            assertNotNull(modSync, "[modSync] table missing in $name")
            listOf(
                "hostCheckingService",
                "hostPreflightFailedTitle",
                "hostPreflightFailedHint",
                "hostContinueWithoutSharing",
                "hostSharingFailed",
                "uploadRequiresSecureService",
                "uploadServiceUnreachable",
                "authServiceUnavailable",
                "originFull",
                "storageFull",
                "originPaused",
                "originMismatch",
                "manifestChanged",
                "originFailed",
                "statusVerifyingOrigin",
                "hostPreparing",
                "hostPreparingTimeout",
                "hostPreparingGone",
                "syncFailed",
                "syncFailedDetail",
                "directChecking",
                "directDownloading",
                "directVerifying",
                "directCaching",
                "directDownloadProgress",
                "directRechecking",
                "directApplying",
                "directFailed",
                "statusUploading",
                "statusReady",
                "statusError",
                "pendingPeersTitle",
                "clearPeers",
                "phaseWaitingHost",
                "phaseDownloading",
                "phaseDownloadingR2",
                "phaseDownloadingRainyun",
                "phaseFallbackRainyun",
                "phaseWaitingNetwork",
                "phaseResumingR2",
                "phaseResumingRainyun",
                "phaseSlowR2Rainyun",
                "phaseApplying",
                "phaseJoining",
                "phaseSynced",
                "cancellingTitle",
                "cancellingDetail",
                "reconnecting",
                "reconnectFailed",
            ).forEach { key ->
                assertTrue(modSync.containsKey(key), "modSync.$key missing in $name")
            }
            val progress = (modSync["directDownloadProgress"] as TomlLiteral).content
            assertEquals("example.rwmod\n50% · 1.0/2.0 MiB",
                MessageFormat.format(progress, "example.rwmod", "50", "1.0", "2.0"),
                "$name: direct download progress must format all arguments and a real line break")
            val room = table["multiplayer"] as? TomlTable
            val roomTable = room?.get("room") as? TomlTable
            assertNotNull(roomTable, "[multiplayer.room] missing in $name")
            listOf(
                "playersStillSyncing",
                "forceStartTitle",
                "forceStartMessage",
                "forceStartConfirm",
            ).forEach { key ->
                assertTrue(roomTable.containsKey(key), "multiplayer.room.$key missing in $name")
            }
        }
    }

    @Test
    fun menuAnnouncementKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val menu = table["menu"] as? TomlTable
            assertNotNull(menu, "[menu] table missing in $name")
            listOf(
                "announcement",
                "announcementLatest",
                "announcementCurrent",
                "announcementUpToDate",
                "announcementUpdateAvailable",
                "announcementNoData",
            ).forEach { key ->
                assertTrue(menu.containsKey(key), "menu.$key missing in $name")
            }
        }
    }

    @Test
    fun replayKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val replays = table["replays"] as? TomlTable
            assertNotNull(replays, "[replays] table missing in $name")
            listOf(
                "title",
                "filter",
                "empty",
                "emptyFiltered",
                "search",
                "recordingOff",
                "loadFailed",
                "count",
                "players",
                "play",
                "sort",
                "group",
                "mapFilter",
                "playerFilter",
                "versionFilter",
                "sortTimeNewest",
                "sortTimeOldest",
                "sortMapAsc",
                "sortMapDesc",
                "sortPlayersDesc",
                "sortPlayersAsc",
                "sortSizeDesc",
                "sortSizeAsc",
                "groupNone",
                "groupMap",
                "groupPlayers",
                "groupDate",
                "groupVersion",
                "dateAll",
                "dateToday",
                "dateWeek",
                "dateMonth",
                "mapAll",
                "playersAll",
                "versionAll",
                "playersUnknown",
                "dateUnknown",
                "versionUnknown",
                "resetFilters",
                "collapseGroup",
                "expandGroup",
                "import",
                "importPreparing",
                "importing",
                "importSuccess",
                "importInvalid",
                "importFailed",
                "importExistsTitle",
                "importExistsMessage",
                "importOverwrite",
            ).forEach { key ->
                assertTrue(replays.containsKey(key), "replays.$key missing in $name")
            }
        }
    }

    @Test
    fun protectedModHintKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val mod = table["mod"] as? TomlTable
            assertNotNull(mod, "[mod] table missing in $name")
            listOf("protectedLoadHint", "protectedLoadHintMany", "starting").forEach { key ->
                assertTrue(mod.containsKey(key), "mod.$key missing in $name")
            }
        }
    }

    @Test
    fun accountKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val account = table["account"] as? TomlTable
            assertNotNull(account, "[account] table missing in $name")
            listOf(
                "title",
                "loginTitle",
                "loginHint",
                "registerTitle",
                "registerHint",
                "identifier",
                "username",
                "nickname",
                "nicknameOptional",
                "changeNickname",
                "email",
                "code",
                "sendCode",
                "forgotPassword",
                "loginWithEmailCode",
                "loginWithPassword",
                "displayName",
                "password",
                "confirmPassword",
                "passwordMismatch",
                "identifierRequired",
                "passwordRequired",
                "switchToRegister",
                "switchToLogin",
                "notLoggedInTitle",
                "notLoggedInBody",
                "login",
                "register",
                "logout",
                "logoutConfirmTitle",
                "logoutConfirmBody",
                "refresh",
                "loggedIn",
                "loading",
                "profileFailed",
                "profileSection",
                "multiplayerNameBound",
                "sessionExpired",
            ).forEach { key ->
                assertTrue(account.containsKey(key), "account.$key missing in $name")
            }
            val accountError = table["accountError"] as? TomlTable
            assertNotNull(accountError, "[accountError] table missing in $name")
            listOf(
                "unauthorized",
                "badCredentials",
                "rateLimited",
                "usernameTaken",
                "nicknameTaken",
                "invalidCode",
                "network",
            ).forEach { key ->
                assertTrue(accountError.containsKey(key), "accountError.$key missing in $name")
            }
            val settings = table["settings"] as? TomlTable
            assertNotNull(settings, "[settings] table missing in $name")
            assertTrue(settings.containsKey("accountApiUrl"), "settings.accountApiUrl missing in $name")
            assertTrue(settings.containsKey("accountAppKey"), "settings.accountAppKey missing in $name")
        }
    }

    @Test
    fun friendsKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val friends = table["friends"] as? TomlTable
            assertNotNull(friends, "[friends] table missing in $name")
            listOf(
                "title",
                "add",
                "addTitle",
                "addHint",
                "alreadyAdded",
                "cannotAddSelf",
                "empty",
                "noMessages",
                "send",
                "inputHint",
                "chatTitle",
                "incoming",
                "outgoing",
                "accept",
                "reject",
                "cancel",
                "requestSent",
                "delete",
            ).forEach { key ->
                assertTrue(friends.containsKey(key), "friends.$key missing in $name")
            }
        }
    }

    @Test
    fun themesKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val themes = table["themes"] as? TomlTable
            assertNotNull(themes, "[themes] table missing in $name")
            listOf(
                "title",
                "manageEntry",
                "pageSubtitle",
                "installedCount",
                "currentAppearance",
                "builtIn",
                "restoreDefault",
                "emptyTitle",
                "importFirst", "gameArtFailed", "retryGameArt", "gameArtSessionActive",
                "import",
                "importing",
                "refresh",
                "enable",
                "disable",
                "inUse",
                "delete",
                "deleteConfirmTitle",
                "deleteConfirmBody",
                "empty",
                "importSuccess",
                "importFailed",
                "invalidFile",
                "activeHint",
                "hasGameArt",
                "applyingGameArt",
            ).forEach { key ->
                assertTrue(themes.containsKey(key), "themes.$key missing in $name")
            }
            val settings = table["settings"] as TomlTable
            listOf(
                "saveChanges", "themeAppearance", "themeBackground", "themeInterface", "themePackHint", "themePackActive",
                "chooseBackgroundImage", "clearBackgroundImage", "backgroundDefaultHint",
                "backgroundCustomHint", "backgroundThemeHint", "themeMusicHint", "themeMusic", "restoreThemeBackground",
            ).forEach { key ->
                assertTrue(settings.containsKey(key), "settings.$key missing in $name")
            }
        }
    }

    @Test
    fun memoryKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val memory = table["memory"] as? TomlTable
            assertNotNull(memory, "[memory] table missing in $name")
            listOf(
                "title",
                "sampling",
                "javaHeap",
                "processResident",
                "totalPhysical",
                "physicalUsage",
                "nativeHeap",
                "unavailable",
                "headroom",
                "explanation",
                "elevated",
                "critical",
            ).forEach { key ->
                assertTrue(memory.containsKey(key), "memory.$key missing in $name")
            }
        }
    }
    @Test
    fun inGameAssistKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val settings = table["settings"] as TomlTable
            assertTrue(settings.containsKey("inGameAssist"))
            val hud = table["inGameAssist"] as TomlTable
            listOf("all", "buildings", "sea", "air", "land", "buildingRange", "unitRange",
                "selectedRange", "rangeNever", "rangeLand", "rangeAir", "rangeAll").forEach { key ->
                assertTrue(hud.containsKey(key), "inGameAssist.$key missing in $name")
            }
        }
    }

    @Test
    fun gameplayHallDisplayKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val table = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val hall = assertNotNull(table["gameplayHall"] as? TomlTable, "[gameplayHall] table missing in $name")
            listOf(
                "premiereBadge", "onlineSection", "classicSection", "artPackTag", "expansionTag",
                "serverOnlineSingle", "serversOnline", "playersOnline", "moreModesTitle", "moreModesSubtitle",
                "intelStatusTitle", "intelContentTitle", "intelEcosystemTitle", "intelPlayersCapacity",
                "intelServersTotal", "intelServerReady", "available", "maintenance", "maintenanceNotice", "delistedNotice",
                "developerTest", "testPassword", "enterTest", "testVerifying", "testPasswordIncorrect",
                "testRateLimited", "testAccessFailed", "directoryFailed",
                "intelExpansionDesc", "intelArtPackDesc", "intelPlatformVerified", "intelPlatformVerifiedDesc",
                "intelEcosystemDesc", "emptyDirectoryTitle", "failedDirectoryTitle", "loadingDirectoryTitle", "retry",
            ).forEach { key ->
                assertTrue((hall[key] as? TomlLiteral)?.content?.isNotBlank() == true, "gameplayHall.$key missing in $name")
            }
        }
    }

    @Test
    fun publishToListDialogKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val room = assertNotNull((root["multiplayer"] as? TomlTable)?.get("room") as? TomlTable, "$name: missing multiplayer.room")
            listOf(
                "publishToList", "publishLoading", "publishFetchingTypes", "publishSubmitting", "cancelPublish",
                "publishSuccess", "publishSuccessHint", "publishFailed", "publishFetchTypesFailed", "publishFailedDetail",
                "publishSelectType", "publishRoomNameLabel", "publishRoomNameHint", "publishSelectTypeHint",
                "publishSelectedType", "publishSelectedTypes", "publishTypeRequired", "publishTypeDefault",
                "publishBadgeConnecting", "publishBadgeBroadcasting", "publishBadgeReady",
                "publishStepConnect", "publishStepConfigure", "publishStepVerify",
                "publishBeaconHint", "publishBeaconPinged", "publishBeaconPingCount",
                "publishWaitTipConnect1", "publishWaitTipConnect2", "publishWaitTipConnect3",
                "publishWaitTipSubmit1", "publishWaitTipSubmit2", "publishWaitTipSubmit3", "publishWaitTipSubmit4",
                "publishNameLockedBadge", "publishNameEditableBadge", "publishModSyncTagBadge",
                "publishModSyncAutoHint", "publishModSyncTypeMissing",
            ).forEach { key ->
                assertTrue((room[key] as? TomlLiteral)?.content?.isNotBlank() == true, "$name: missing multiplayer.room.$key")
            }
        }
    }

    @Test
    fun hostGameDialogKeysExistInAllBundles() {
        bundleNames.forEach { name ->
            val root = Toml.parseToTomlTable(File(bundleDir, name).readText())
            val multiplayer = assertNotNull(root["multiplayer"] as? TomlTable, "$name: missing multiplayer")
            val hostDialog = assertNotNull(multiplayer["hostDialog"] as? TomlTable, "$name: missing multiplayer.hostDialog")
            listOf(
                "badge", "subtitle",
                "protocolBadgeQ", "protocolBadgeR",
                "protocolFormatQ", "protocolFormatR",
                "protocolHintT", "protocolHintQ", "protocolHintR",
                "roomIdLabel", "roomIdPlaceholder", "roomIdAutoHint",
                "sectionMods", "modsReadyCount", "modsNoneEnabled", "modsNetworkOnly", "modsHintOff",
                "transferModTitle", "transferModBadge",
                "transferModNeedMods", "transferModNeedLogin", "transferModHintOn", "transferModHintOff",
                "paramsAllDefault", "paramsCustomCount", "paramsReset",
                "placeholderDefault", "placeholderMaxPlayer",
                "summaryVanilla", "summaryModded", "summaryModSync",
                "summaryDefaultHint", "summaryCustomHint",
                "confirmBadge", "noticeBadge", "backToConfig",
            ).forEach { key ->
                assertTrue(
                    (hostDialog[key] as? TomlLiteral)?.content?.isNotBlank() == true,
                    "$name: missing multiplayer.hostDialog.$key",
                )
            }
        }
    }

}
