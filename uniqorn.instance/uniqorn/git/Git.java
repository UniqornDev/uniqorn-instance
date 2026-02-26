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
	
	/**
	 * Parses the branch name from a HEAD symbolic ref string.
	 * Handles multi-segment branch names like {@code feature/foo}.
	 * @param head the raw HEAD content, e.g. {@code "ref: refs/heads/main\n"}
	 * @return the branch name, e.g. {@code "main"} or {@code "feature/foo"}
	 */
	static String headBranch(String head)
	{
		// "ref: refs/heads/<branch>\n" — skip past "refs/heads/" (16 chars after "ref: ")
		return head.substring(16).trim();
	}
}
