#include <CoreFoundation/CoreFoundation.h>
#include <limits.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv)
{
    CFBundleRef app = CFBundleGetMainBundle();
    CFURLRef directory = app ? CFBundleCopyResourcesDirectoryURL(app) : NULL;
    if (directory == NULL) {
        fputs("AvaNevis cannot locate its bundled resources.\n", stderr);
        return EXIT_FAILURE;
    }

    char resources[PATH_MAX];
    Boolean found = CFURLGetFileSystemRepresentation(directory, true, (UInt8 *)resources, sizeof(resources));
    CFRelease(directory);
    if (!found) {
        fputs("AvaNevis cannot read the path to its bundled resources.\n", stderr);
        return EXIT_FAILURE;
    }

    char python[PATH_MAX];
    char script[PATH_MAX];
    if (snprintf(python, sizeof(python), "%s/python/bin/python3.13", resources) >= (int)sizeof(python) ||
        snprintf(script, sizeof(script), "%s/launcher.pyc", resources) >= (int)sizeof(script)) {
        fputs("The AvaNevis installation path is too long.\n", stderr);
        return EXIT_FAILURE;
    }

    char **arguments = calloc((size_t)argc + 4, sizeof(*arguments));
    if (arguments == NULL) {
        perror("AvaNevis launcher");
        return EXIT_FAILURE;
    }
    arguments[0] = python;
    arguments[1] = "-I";
    arguments[2] = "-B";
    arguments[3] = script;
    for (int i = 1; i < argc; ++i) {
        arguments[i + 3] = argv[i];
    }
    execv(python, arguments);
    perror("AvaNevis Python runtime");
    free(arguments);
    return EXIT_FAILURE;
}
