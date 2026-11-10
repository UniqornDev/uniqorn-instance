package local;

import java.util.Map;
import java.util.Set;

import aeonics.entity.Database;
import aeonics.entity.Registry;
import aeonics.entity.Storage;
import aeonics.git.GitRepo;
import aeonics.http.HttpException;
import uniqorn.internal.UniqornGitRepo;

public class Constants
{
	public static final String PLAN_TRIAL = "trial";
	public static final String PLAN_PERSONAL = "personal";
	public static final String PLAN_TEAM = "team";
	public static final String PLAN_ENTERPRISE = "enterprise";
	public static final String PLAN_CUSTOM = "custom";

	/**
	 * Plans that run on a dedicated (non-mutualized) host. These are the only plans on which code
	 * restrictions may be lifted: unsafe code can only compromise its own tenant when there is no
	 * co-located tenant to reach. On a mutualized host the restrictions always apply, regardless of
	 * the {@code safecode} config setting.
	 */
	public static final Set<String> DEDICATED_PLANS = Set.of(PLAN_TEAM, PLAN_ENTERPRISE, PLAN_CUSTOM);

	/**
	 * The fixed public-client id of the first-party instance panel app, registered against the OIDC
	 * broker at boot ({@code Main.registerApps}). Referenced by the tenant-facing app management
	 * endpoints to keep this system registration hidden and undeletable.
	 */
	public static final String PANEL_CLIENT_ID = "f8f9c518ce8bf1eda6a38c4ee4ebf123528b9fd7a1a1ca6243b602e40e4b90af";

	public static final String ROOT_STORAGE = "22200000-2500000000000000";
	public static final String LOCAL_STORAGE = "22200000-2400000000000000";
	public static final String LOCAL_DATABASE = "22200000-2600000000000000";
	public static final String GIT_REPO = "22200000-2700000000000000";
	public static final String MCP = "22200000-2800000000000000";
	public static final String APP_STORAGE = "22200000-2900000000000000";
	public static final String GIT_POLICY = "22200000-2a00000000000000";
	public static final String GIT_RULE = "22200000-2b00000000000000";

	/**
	 * Returns the root storage. It is created at boot from the rootstorage setting: when that failed,
	 * this fails at once with a clear error instead of letting the caller run into a missing storage.
	 * @return the root storage
	 * @throws HttpException 503 when the root storage is not available
	 */
	static Storage.Type rootStorage()
	{
		Storage.Type storage = Registry.of(Storage.class).get(ROOT_STORAGE);
		if( storage == null ) throw new HttpException(503, "The root storage is not available: check the rootstorage setting");
		return storage;
	}

	/**
	 * Returns the git repository. It is created at boot in the root storage: when that failed,
	 * this fails at once with a clear error instead of letting the caller run into a missing repository.
	 * @return the git repository
	 * @throws HttpException 503 when the git repository is not available
	 */
	static UniqornGitRepo.Type gitRepo()
	{
		GitRepo.Type repo = Registry.of(GitRepo.class).get(GIT_REPO);
		if( repo == null ) throw new HttpException(503, "The git repository is not available: check the rootstorage setting");
		return repo.cast();
	}

	static final Map<String, Class<? extends Storage>> STORAGES = Map.of(
		"gpc", Storage.class,
		"aws", uniqorn.storage.AWS.class,
		"ms", Storage.class,
		"s3", Storage.class,
		"file", uniqorn.storage.File.class
	);

	static final Map<String, Class<? extends Database>> DATABASES = Map.of(
		"pgsql", uniqorn.database.Pgsql.class,
		"mariadb", uniqorn.database.Mariadb.class,
		"sqlite", uniqorn.database.Sqlite.class
	);
}
