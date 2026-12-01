package dev.wm6rport.server

import dev.wm6rport.server.port.CardEdit

/**
 * One change of 改卡 to a car: a call of [Wm6rCardEditor]. The app makes it on its copy of a custom server's save and
 * sends it ([toProto]); the server replays it on its own ([apply], Wm6rPortApi) with the same editor and its rules.
 * [data] gives the game's data to the edits that check against it (names, titles, items).
 */
sealed class Wm6rCardEdit {
    abstract fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData)

    abstract fun toProto(): CardEdit

    data class Name(val text: String) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setName(text, data())
        override fun toProto(): CardEdit = CardEdit.newBuilder().setName(text).build()
    }

    data class Title(val title: String) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setTitle(title, data())
        override fun toProto(): CardEdit = CardEdit.newBuilder().setTitle(title).build()
    }

    data class Tune(val power: Int, val handling: Int) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setTune(power, handling)
        override fun toProto(): CardEdit =
            CardEdit.newBuilder().setTune(CardEdit.Tune.newBuilder().setPower(power).setHandling(handling)).build()
    }

    data object FullTune : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.fullTune()
        override fun toProto(): CardEdit = CardEdit.newBuilder().setFullTune(true).build()
    }

    data class Level(val level: Int) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setLevel(level)
        override fun toProto(): CardEdit = CardEdit.newBuilder().setLevel(level).build()
    }

    data class DressupPoint(val points: Int) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setDressupPoint(points)
        override fun toProto(): CardEdit = CardEdit.newBuilder().setDressupPoint(points).build()
    }

    data class StoryEpisode(val episode: Int) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setStoryEpisode(episode)
        override fun toProto(): CardEdit = CardEdit.newBuilder().setStoryEpisode(episode).build()
    }

    data object ClearStory : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.clearStory()
        override fun toProto(): CardEdit = CardEdit.newBuilder().setClearStory(true).build()
    }

    data class Stock(val stock: Wm6rStock, val ids: Set<Int>) : Wm6rCardEdit() {
        override fun apply(car: Wm6rCardEditor, data: () -> Wm6rGameData) = car.setUnlocked(stock, ids, data())
        override fun toProto(): CardEdit = CardEdit.newBuilder()
            .setStock(CardEdit.Stock.newBuilder().setStock(stock.name).addAllIds(ids.sorted())).build()
    }

    companion object {
        /** The edit [edit] stands for; IllegalArgumentException when it is none this server knows. */
        fun from(edit: CardEdit): Wm6rCardEdit = when (edit.editCase) {
            CardEdit.EditCase.NAME -> Name(edit.name)
            CardEdit.EditCase.TITLE -> Title(edit.title)
            CardEdit.EditCase.TUNE -> Tune(edit.tune.power, edit.tune.handling)
            CardEdit.EditCase.FULL_TUNE -> FullTune
            CardEdit.EditCase.LEVEL -> Level(edit.level)
            CardEdit.EditCase.DRESSUP_POINT -> DressupPoint(edit.dressupPoint)
            CardEdit.EditCase.STORY_EPISODE -> StoryEpisode(edit.storyEpisode)
            CardEdit.EditCase.CLEAR_STORY -> ClearStory
            CardEdit.EditCase.STOCK -> Stock(
                Wm6rStock.entries.find { it.name == edit.stock.stock } ?: throw IllegalArgumentException("no stock ${edit.stock.stock}"),
                edit.stock.idsList.toSet())
            else -> throw IllegalArgumentException("no edit")
        }
    }
}
