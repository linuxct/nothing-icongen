package space.linuxct.nothing.icongen;

import space.linuxct.nothing.icongen.IWirelessIdentity;

interface IWirelessSetup {
    const int SECURE_SETTINGS = 1;
    const int SYSTEM_SETTINGS = 2;
    const int HAS_IDENTITY = 4;

    int status();
    boolean adopt(IWirelessIdentity source, String host, int port);
}
