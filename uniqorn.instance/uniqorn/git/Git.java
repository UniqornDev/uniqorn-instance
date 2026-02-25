package uniqorn.git;

import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.manager.Config;
import aeonics.manager.Manager;

public class Git
{
	/**
	 * Returns the storage for the git repository
	 * @return the storage for the git repository, or null if not defined
	 */
	public static Storage.Type store()
	{
		return Registry.of(Storage.class).get(Manager.of(Config.class).get(Git.class, "storage").asString());
	}
	
	/**
	 * Returns the root path of the git repository in the storage
	 * @return the root path of the git repository in the storage, or null if not defined
	 */
	public static String root()
	{
		return Manager.of(Config.class).get(Git.class, "root").asString();
	}
}
