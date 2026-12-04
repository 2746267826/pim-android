package com.pim.core.di

import android.content.Context
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthSessionStore
import com.pim.core.auth.ServerBoundSetupCoordinator
import com.pim.core.auth.ServerBoundSetupTransport
import com.pim.core.auth.ServerBoundLoginTransport
import com.pim.core.auth.SetupServerBinding
import com.pim.core.auth.SetupServerIdentitySource
import com.pim.core.auth.TokenManager
import com.pim.core.contract.SetupInitializeRequest
import com.pim.core.contract.SetupStatusResponse
import com.pim.core.contract.StringApiResponse
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.ApiService
import com.pim.core.network.AuthInterceptor
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.network.RetrofitAuthRefreshOperation
import com.pim.core.network.applyPimApiTimeouts
import com.pim.core.settings.ServerSettingsStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CoreModule {

    @Provides
    @Singleton
    fun provideTokenManager(@ApplicationContext context: Context): TokenManager {
        return TokenManager(context)
    }

    @Provides
    @Singleton
    fun provideAuthSessionStore(tokenManager: TokenManager): AuthSessionStore {
        return tokenManager
    }

    @Provides
    @Singleton
    fun provideServerBoundLoginTransport(
        apiClientProvider: dagger.Lazy<ApiClientProvider>
    ): ServerBoundLoginTransport {
        return ServerBoundLoginTransport { serverIdentity, request ->
            apiClientProvider.get()
                .refreshApiServiceForServer(serverIdentity)
                .login(request)
        }
    }

    @Provides
    @Singleton
    fun provideServerBoundSetupTransport(
        apiClientProvider: dagger.Lazy<ApiClientProvider>
    ): ServerBoundSetupTransport {
        return object : ServerBoundSetupTransport {
            override suspend fun getStatus(serverIdentity: String): SetupStatusResponse {
                return apiClientProvider.get()
                    .setupApiServiceForServer(serverIdentity)
                    .getSetupStatus()
            }

            override suspend fun initialize(
                serverIdentity: String,
                request: SetupInitializeRequest
            ): StringApiResponse {
                return apiClientProvider.get()
                    .setupApiServiceForServer(serverIdentity)
                    .initializeSetup(request)
            }
        }
    }

    @Provides
    @Singleton
    fun provideServerBoundSetupCoordinator(
        settingsStore: ServerSettingsStore,
        transport: ServerBoundSetupTransport
    ): ServerBoundSetupCoordinator {
        return ServerBoundSetupCoordinator(
            SetupServerIdentitySource {
                settingsStore.getServerBinding()?.let { binding ->
                    SetupServerBinding(binding.identity, binding.generation)
                }
            },
            transport
        )
    }

    @Provides
    @Singleton
    fun provideJson(): Json = Json { ignoreUnknownKeys = true }

    @Provides
    @Singleton
    fun provideAuthRefreshOperation(
        apiClientProvider: dagger.Lazy<ApiClientProvider>
    ): AuthRefreshOperation {
        return RetrofitAuthRefreshOperation(
            refreshCall = { serverIdentity, request ->
                apiClientProvider.get()
                    .refreshApiServiceForServer(serverIdentity)
                    .refresh(request)
            }
        )
    }

    @Provides
    @Singleton
    fun provideAuthRefreshCoordinator(
        sessionStore: AuthSessionStore,
        refreshOperation: AuthRefreshOperation
    ): AuthRefreshCoordinator {
        return AuthRefreshCoordinator(sessionStore, refreshOperation)
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        sessionStore: AuthSessionStore,
        refreshCoordinator: AuthRefreshCoordinator,
        settingsStore: ServerSettingsStore
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .applyPimApiTimeouts()
            .addInterceptor(AuthInterceptor(sessionStore, refreshCoordinator, settingsStore))
            .build()
    }

    @Provides
    @Singleton
    fun provideApiService(apiClientProvider: ApiClientProvider): ApiService {
        return apiClientProvider.dynamicApiService()
    }
}
