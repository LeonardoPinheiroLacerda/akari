package io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.config;

import io.github.leonardopinheirolacerda.akari.domain.storageprovider.provider.annotation.Obscure;
import jakarta.validation.constraints.NotBlank;

/**
 * Schema da configuração exigida por um provider do tipo SMB.
 *
 * @param host hostname ou IP do servidor SMB; obrigatório e não pode estar em branco
 * @param username usuário do servidor SMB; obrigatório e não pode estar em branco
 * @param password senha do usuário; obrigatória e não pode estar em branco
 */
public record SmbConfig(

        @NotBlank(message = "O host é obrigatório para o provider SMB")
        String host,

        @NotBlank(message = "O username é obrigatório para o provider SMB")
        String username,

        @Obscure
        @NotBlank(message = "A senha é obrigatória para o provider SMB")
        String password
) {
}
