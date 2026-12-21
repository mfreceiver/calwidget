package cn.vectory.calwidget.di

interface CollectionVisibilityEffects {
    suspend fun hideCalendar(id: String)
    suspend fun invalidateCalendar(id: String)
    suspend fun hideTodos(id: String)
}
