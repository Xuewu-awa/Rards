-- RARDS 冒烟测试：确认 kmod loader 已经在游戏进程里跑起来了。
-- 加载成功后，kmod/logs/kmod.log 里会出现以 [hello_rads] 开头的几行。

local function line(value)
    Log.info("[hello_rads] " .. tostring(value))
end

line("loaded")
line("kmod.version      = " .. tostring(kmod.version))
line("kmod.api          = " .. tostring(kmod.api))
line("kmod.flavor       = " .. tostring(kmod.flavor))
line("kmod.game_version = " .. tostring(kmod.game_version))
line("kmod.paths.root   = " .. tostring(kmod.paths and kmod.paths.root))
line("kmod.paths.mods   = " .. tostring(kmod.paths and kmod.paths.mods))

-- 之后再确认一次：等引擎跑起来一会儿，看看游戏线程是否还在
ExecuteWithDelay(5000, function()
    Log.info("[hello_rads] 5 秒后仍在运行，游戏版本 " .. tostring(kmod.game_version))
end)
