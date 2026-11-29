using BunnyU.Core;

internal static class VolumeSettingsTests
{
    public static void Run(Action<bool,string> check)
    {
        var root=Path.Combine(Path.GetTempPath(),"bunny-volume-"+Guid.NewGuid().ToString("N"));
        try
        {
            var path=Path.Combine(root,"settings.json");var settings=new DownloadSettings(path);
            check(settings.LoadPreferences().Volume==50,"missing saved volume defaults to fifty percent");
            settings.SavePreferences(new(VolumeStepPercent:7,PlaybackQuality:PlaybackQuality.Highest));settings.SaveVolume(37);
            var restored=new DownloadSettings(path).LoadPreferences();
            check(restored.Volume==37&&restored.VolumeStepPercent==7&&restored.PlaybackQuality==PlaybackQuality.Highest,"volume survives restart without overwriting other preferences");
            settings.SavePreferences(new(VolumeStepPercent:12));settings.SaveDirectory(root);
            check(settings.LoadPreferences().Volume==37,"saving preferences or download location preserves remembered volume");
            settings.SaveVolume(0);check(new DownloadSettings(path).LoadPreferences().Volume==0,"muted volume persists as zero");
            settings.SaveVolume(100);check(settings.LoadPreferences().Volume==100,"maximum volume persists");
            try{settings.SaveVolume(101);throw new Exception("invalid volume accepted");}catch(BunnyApiException){check(settings.LoadPreferences().Volume==100,"invalid volume cannot overwrite saved value");}
            File.WriteAllText(path,"{\"volume\":-20}");check(settings.LoadPreferences().Volume==50,"invalid stored volume uses safe default");
        }
        finally{if(Directory.Exists(root))Directory.Delete(root,true);}
    }
}
