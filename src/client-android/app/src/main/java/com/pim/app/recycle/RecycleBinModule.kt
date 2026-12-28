package com.pim.app.recycle

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RecycleBinModule {
    @Binds
    @Singleton
    abstract fun bindRecycleBinDataSource(
        source: ApiRecycleBinDataSource,
    ): RecycleBinDataSource
}
