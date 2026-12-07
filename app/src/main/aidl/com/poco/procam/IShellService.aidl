package com.poco.procam;

interface IShellService {
    // Transaction code 16777114 wajib untuk Shizuku UserService
    void destroy() = 16777114;

    String exec(String command) = 1;
}
