package com.carettafriends.data

import com.carettafriends.content.randomGuardianName
import com.carettafriends.domain.AppState
import com.carettafriends.domain.Badge
import com.carettafriends.domain.Beach
import com.carettafriends.domain.Community
import com.carettafriends.domain.CommunityKind
import com.carettafriends.domain.Fact
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.GuideArticle
import com.carettafriends.domain.Member
import com.carettafriends.domain.MemberRole
import com.carettafriends.domain.Profile

/** Canonical seeded beaches (the offline FK fallback). Bıdı Bıdı at its real coastal cove; every
 *  other beach is auto-discovered from OSM. This is the source of truth used to reconcile stale
 *  cached copies (e.g. an earlier inland "bidibidi") back to the correct coordinate. */
internal fun seedBeaches(communityId: String): List<Beach> = listOf(
    Beach("bidibidi", communityId, "Bıdı Bıdı", "Gazipaşa", GeoPoint(36.2529, 32.2869), protected = true),
)

// Clean first-run state: real reference data (community + beaches + facts + guide) but NO demo
// activity — nests/markers/patrols start empty and are filled by real volunteers. Profile is a
// fresh organiser. (Beach coordinates are approximate placeholders — refine with on-site GPS.)
/** Our own (primary) community — static reference data, reconciled onto existing installs at load. */
internal fun seedCommunity(): Community = Community(
    id = "gazipasa-caretta",
    name = "Gazipaşa Caretta",
    tagline = "Protecting loggerheads & sand lilies",
    taglineRu = "Защищаем логгерхедов и песчаные лилии",
    taglineTr = "Caretta ve kum zambaklarını koruyoruz",
    description = "Local volunteers protecting loggerhead (Caretta caretta) nests along Gazipaşa's " +
        "beaches — finding and marking nests, watching the ~50-day incubation, guarding hatchling " +
        "emergences and recording excavation counts, plus beach clean-ups and awareness. " +
        "Community-run, working to Türkiye's national monitoring standards.",
    descriptionRu = "Местные волонтёры защищают гнёзда черепах-логгерхедов (Caretta caretta) на пляжах " +
        "Газипаши — находят и отмечают гнёзда, следят за ~50-дневной инкубацией, охраняют выход " +
        "черепашат и ведут учёт при вскрытии, а также убирают пляжи и просвещают людей. " +
        "Работаем силами сообщества по национальным стандартам мониторинга Турции.",
    descriptionTr = "Yerel gönüllüler Gazipaşa plajlarında caretta (Caretta caretta) yuvalarını koruyor — " +
        "yuvaları bulup işaretliyor, ~50 günlük kuluçkayı izliyor, yavru çıkışlarını koruyor ve kazı " +
        "sayımlarını kaydediyor; ayrıca plaj temizliği ve farkındalık çalışmaları yapıyor. " +
        "Topluluk yönetiminde, Türkiye'nin ulusal izleme standartlarına göre çalışıyor.",
    websiteUrl = "https://carettafriends.com",
    whatsappUrl = "https://wa.me/905013794326",
    instagramUrl = "https://www.instagram.com/gazipasa_caretta_ve_kumzambagi",
    center = GeoPoint(36.268, 32.319),   // registered in Gazipaşa town (orange hub square)
    phone = "+90 501 379 4326",
    email = "info@carettafriends.com",
    kind = CommunityKind.COMMUNITY,
    // Türkiye's permitting authority for nesting-beach work (excavation, organized events): the
    // Ministry's DKMP regional directorate for Antalya. Other countries/communities set their own.
    authorityName = "DKMP 6. Bölge Müdürlüğü (Antalya)",
    authorityUrl = "https://bolge6.tarimorman.gov.tr",
)

internal fun seedState(): AppState {
    val community = seedCommunity()
    // Only Bıdı Bıdı is seeded (real OSM coordinate) — every other beach is auto-discovered from
    // OpenStreetMap at runtime (see BeachDiscovery), so no per-city hand-entered lists.
    return AppState(
        community = community,
        beaches = seedBeaches(community.id),
        nests = emptyList(),
        markers = emptyList(),
        patrols = emptyList(),
        facts = listOf(
            Fact("f1", "🌡️", "Warmer sand makes more females — above ~29°C a nest skews female."),
            Fact("f2", "🌙", "Hatchlings emerge mostly at night and find the sea by the bright horizon."),
            Fact("f3", "🔦", "Artificial light disorients hatchlings — keep beaches dark in nesting season."),
        ),
        guide = listOf(
            GuideArticle("g1", "🥚", "Found a nest? Do this", "https://carettafriends.com/en/what-you-can-do/found-nest"),
            GuideArticle("g2", "🔦", "No flash, no lights at night", "https://carettafriends.com/en/what-you-can-do/found-nest"),
            GuideArticle("g3", "🚸", "Found a turtle / disturbance?", "https://carettafriends.com/en/what-you-can-do/found-turtle"),
            GuideArticle("g4", "🐣", "Helping stuck hatchlings out", "https://carettafriends.com/en/what-you-can-do/found-nest"),
        ),
        badges = listOf(
            Badge("first_nest", "🥚", "First nest", false),
            Badge("first_dig", "⛏️", "First excavation", false),
            Badge("rescuer", "🐢", "Rescuer", false),
            Badge("season50", "👑", "Season 50", false),
        ),
        profile = Profile(
            // A guardian name instead of the shared literal "Volunteer": every install had the same
            // one, so nobody could tell whose find a nest was. Replaceable in the profile.
            displayName = randomGuardianName(systemLanguage()), avatar = "🐢", role = "Guardian",
            // Open in the phone's language — most volunteers here are Turkish-speaking and should
            // not have to hunt for the language picker. Their own pick is persisted and wins after.
            language = systemLanguage(),
            memberRole = MemberRole.BEACH_LEADER, // current user is the organiser → can excavate
        ),
        members = listOf(
            Member("saban", "Şaban", MemberRole.ADMIN, "🧔", note = "Gazipaşa lead"),
            Member("alina", "Alina", MemberRole.VOLUNTEER, "🌸", note = "Helps Şaban · often at Bıdı Bıdı"),
        ),
    )
}
