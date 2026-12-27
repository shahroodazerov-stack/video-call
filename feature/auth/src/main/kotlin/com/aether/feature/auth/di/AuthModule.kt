package com.aether.feature.auth.di

import android.content.Context
import com.aether.feature.auth.contacts.ContactsRepository
import com.aether.feature.auth.contacts.DeviceContactsRepository
import com.aether.feature.auth.data.AccountAuthRepository
import com.aether.feature.auth.data.AuthRepository
import com.aether.feature.auth.link.LinkFlow
import com.aether.feature.auth.link.ManagedLinkFlow
import com.aether.feature.auth.number.AccountChangeNumberGateway
import com.aether.feature.auth.number.ChangeNumberGateway
import com.aether.feature.auth.phone.DefaultRegionSource
import com.aether.feature.auth.phone.PhoneNumbers
import com.aether.feature.auth.phone.TelephonyDefaultRegion
import com.aether.feature.auth.profile.AccountProfileRepository
import com.aether.feature.auth.profile.AvatarProcessor
import com.aether.feature.auth.profile.AvatarRenderer
import com.aether.feature.auth.profile.ProfileRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.michaelrocks.libphonenumber.android.PhoneNumberUtil
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AuthModule {
    @Binds
    abstract fun bindAuthRepository(impl: AccountAuthRepository): AuthRepository

    @Binds
    abstract fun bindDefaultRegion(impl: TelephonyDefaultRegion): DefaultRegionSource

    @Binds
    abstract fun bindProfileRepository(impl: AccountProfileRepository): ProfileRepository

    @Binds
    abstract fun bindContactsRepository(impl: DeviceContactsRepository): ContactsRepository

    @Binds
    abstract fun bindAvatarProcessor(impl: AvatarRenderer): AvatarProcessor

    @Binds
    abstract fun bindChangeNumber(impl: AccountChangeNumberGateway): ChangeNumberGateway

    @Binds
    abstract fun bindLinkFlow(impl: ManagedLinkFlow): LinkFlow

    companion object {
        /** libphonenumber metadata is loaded lazily from the APK's assets per region. */
        @Provides
        @Singleton
        fun providePhoneNumbers(@ApplicationContext context: Context): PhoneNumbers = PhoneNumbers(PhoneNumberUtil.createInstance(context))
    }
}
