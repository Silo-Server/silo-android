package org.siloserver.silo.metadata

import org.siloserver.silo.model.metadata.MetadataAiOnView

/**
 * What a title page offers for its missing translations, which are the
 * title's own description and, on a series page, the shown season's episodes.
 * One Translate starts both. [DescriptionTranslationPhase.Idle] offers it,
 * [DescriptionTranslationPhase.Failed] offers a retry, and
 * [DescriptionTranslationPhase.Translating] shows the title's own progress.
 * Null shows nothing: while only the season translates, its episodes say so.
 * When the server translates on its own, only a failure is worth offering.
 *
 * [item] and [season] are the phase of each translation, or null when that
 * text isn't missing.
 */
fun descriptionTranslationOffer(
    mode: MetadataAiOnView,
    item: DescriptionTranslationPhase?,
    season: DescriptionTranslationPhase?,
): DescriptionTranslationPhase? = when {
    mode == MetadataAiOnView.Off || (item == null && season == null) -> null
    item == DescriptionTranslationPhase.Translating -> DescriptionTranslationPhase.Translating
    season == DescriptionTranslationPhase.Translating -> null
    item == DescriptionTranslationPhase.Failed || season == DescriptionTranslationPhase.Failed ->
        DescriptionTranslationPhase.Failed
    mode == MetadataAiOnView.Button -> DescriptionTranslationPhase.Idle
    else -> null
}
