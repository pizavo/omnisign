package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.usecase.*
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

/**
 * Main application DI module.
 * Platform-specific implementations are registered in separate modules.
 */
val appModule = module {
	singleOf(::AlgorithmExpirationChecker)
	singleOf(::TimestampHashAlgorithmGuard)
	singleOf(::ValidateDocumentUseCase)
	singleOf(::SignDocumentUseCase)
	singleOf(::ListCertificatesUseCase)
	singleOf(::UnlockTokenUseCase)
	singleOf(::LoadFileCertificatesUseCase)
	singleOf(::ListKeystoreCertificatesUseCase)
	singleOf(::ExtendDocumentUseCase)
	singleOf(::CheckArchivalRenewalUseCase)
	singleOf(::GetDocumentTimestampInfoUseCase)
	singleOf(::GetConfigUseCase)
	singleOf(::SetGlobalConfigUseCase)
	singleOf(::ManageProfileUseCase)
	singleOf(::ManageTrustedListsUseCase)
	singleOf(::ManageRenewalJobsUseCase)
	singleOf(::ManagePkcs11LibrariesUseCase)
}
