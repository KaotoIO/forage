package io.kaoto.forage.plugin.config;

import java.io.File;
import org.aesh.command.converter.Converter;
import org.aesh.command.converter.ConverterInvocation;

/**
 * Converts an option value to a {@link File} as written, as the picocli versions of the commands did: a relative path
 * stays relative to the working directory, and {@code ~} is left to the shell. aesh's file converter reads a leading
 * {@code ~} as the start of {@code ~user}, so {@code --dir '~'} would name the parent of the home directory.
 */
public final class LiteralFileConverter implements Converter<File, ConverterInvocation> {

    @Override
    public File convert(ConverterInvocation invocation) {
        return new File(invocation.getInput());
    }
}
