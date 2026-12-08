package local;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import aeonics.Boot;
import aeonics.data.Data;
import aeonics.entity.*;
import aeonics.entity.security.Group;
import aeonics.entity.security.Multifactor;
import aeonics.entity.security.Provider;
import aeonics.entity.security.Role;
import aeonics.entity.security.Token;
import aeonics.entity.security.User;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Scheduler;
import aeonics.manager.Security;
import aeonics.http.Endpoint.Rest;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.util.Functions;
import aeonics.util.Json;
import aeonics.util.StringUtils;
import aeonics.util.Tuples.Quadruple;
import aeonics.util.Tuples.Triple;
import aeonics.util.Tuples.Tuple;
import uniqorn.*;
import uniqorn.internal.GitSync;
import uniqorn.internal.Globals;
import aeonics.git.Bare;
import aeonics.git.Git;
import aeonics.git.GitRepo;
import aeonics.git.Operations;

/**
 * This class regroups all the local-instance apis
 */
@SuppressWarnings("unused")
public class ContributorEndpoints
{
	static final String ROOT = "/api/contributor";
	
	/**
	 * The number of most recent versions of an endpoint the panel lists and reads: a git client reads the whole history
	 */
	static final int VERSIONS = 10;

	private ContributorEndpoints() { /* no instances */ }
	
	/**
	 * Declares an environment parameter, so that its value is written to snapshots and survives a restart.
	 * @param key the config name, with its env. prefix
	 * @param description the description given by the user
	 */
	static void declareEnv(String key, String description)
	{
		Manager.of(Config.class).declare(Api.class, new Parameter(key)
			.summary("Environment parameter")
			.description(description)
			.format(Parameter.Format.TEXT)
			.optional(true));
	}

	private static GitRepo.Type repo() { return Constants.gitRepo(); }
	
	/**
	 * Returns the app storage path of a file of the www folder, following the same rule as a push.
	 * @param path the path relative to the www folder, as received
	 * @return the path relative to the www folder
	 * @throws HttpException 400 if the path is refused
	 */
	private static String wwwAsset(String path)
	{
		String asset = path == null ? null : GitSync.assetPath(GitSync.www + "/" + path);
		if( asset == null ) throw new HttpException(400, "Invalid file path: directory entries, control or format characters, backslashes and empty, '.' or '..' segments are not allowed");
		return asset;
	}

	/**
	 * Runs a change of the workspaces or endpoints under the lock of the repository store first, then under the lock of
	 * its kind: the order a push takes them in, so that a push and a change made here never wait on each other in
	 * reverse order
	 * @param kind the workspace or endpoint class, the lock of that kind
	 * @param change the change
	 * @return the answer of the change
	 * @throws Exception if the change fails
	 */
	private static Data locked(Class<?> kind, Functions.Supplier<Data> change) throws Exception
	{
		synchronized( repo().store() )
		{
			synchronized( kind ) { return change.get(); }
		}
	}

	/**
	 * Commits a change of the www folder, then applies that commit to the app storage through the same handler as a
	 * push, so that the files git holds are only ever written from git. Both run under the lock of the repository
	 * store, so that two changes are applied in the order of their commits.
	 * @param repo the instance repository
	 * @param commit the change to commit
	 * @return true if a commit was made
	 * @throws HttpException 400 if git refuses the change, nothing is changed; 500 if there is no app storage, nothing
	 * is changed, or if the change is committed but the app storage could not apply it
	 */
	private static boolean commitWww(GitRepo.Type repo, Runnable commit)
	{
		if( GitSync.appStorage == null ) throw new HttpException(500, "No app storage");
		synchronized( repo.store() )
		{
			String before = Bare.latestCommit(repo.store(), repo.root(), null);
			try { commit.run(); }
			catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
			String after = Bare.latestCommit(repo.store(), repo.root(), null);
			if( Objects.equals(before, after) ) return false;
			applyWww(Bare.affectedFiles(repo.store(), repo.root(), before, after));
			return true;
		}
	}

	/**
	 * Applies the files of a commit of the www folder to the app storage through the push handler
	 * @param changes the files of the commit (repository path, previous content, new content)
	 * @throws HttpException 500 if a file is committed but the app storage could not apply it
	 */
	private static void applyWww(Set<Triple<String, byte[], byte[]>> changes)
	{
		String report = GitSync.apply(changes);
		for( String line : report.split("\n") )
		{
			if( !line.startsWith("[@Uniqorn] ") ) continue;
			Data status = Json.decode(line.substring("[@Uniqorn] ".length()));
			if( "error".equals(status.asString("status")) )
				throw new HttpException(500, "The file is committed but the app storage could not apply it: "
					+ Objects.requireNonNullElse(status.asString("error"), "unknown error"));
		}
	}

	/**
	 * Normalizes a storage path sent by the caller
	 * @param path the path, as received
	 * @return the normalized path
	 * @throws HttpException 400 if the path holds a character that is not printable text
	 */
	private static String storagePath(String path)
	{
		try { return Storage.normalize(path); }
		catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
	}

	/**
	 * Returns the location on disk of a contributor file storage or sqlite database, derived from its name, so that
	 * two of them never share or nest: a storage is the folder {@code storages/<name>}, a database the file
	 * {@code databases/<name>.db}, both in the contributor storage area.
	 * @param kind the folder of that kind, {@code storages} or {@code databases}
	 * @param name the name, a single segment
	 * @param extension the file extension, empty for a folder
	 * @return the location
	 * @throws HttpException 400 if the name is not a single safe segment of at most 50 characters
	 */
	private static String location(String kind, String name, String extension)
	{
		if( name == null || name.isEmpty() || name.length() > 50 || name.equals(".") || name.equals("..")
			|| name.codePoints().anyMatch(c -> c == '/' || c == '\\' || c == '?') )
			throw new HttpException(400, "Invalid name: at most 50 characters, '/', '\\', '?' and the names '.' and '..' are not allowed");
		// the characters a storage path refuses are refused in a name too
		try { Storage.normalize(name); }
		catch(IllegalArgumentException e) { throw new HttpException(400, "Invalid name: characters that are not printable text are not allowed"); }
		return Manager.of(Config.class).get(Api.class, "rootstorage").asString() + "/" + Manager.of(Config.class).get(Api.class, "storage").asString()
			+ "/" + kind + "/" + name + extension;
	}

	/**
	 * Removes from disk the location of a contributor file storage or sqlite database that is bound to its own
	 * location, the one {@link #location(String, String, String)} derives: its folder with all its content, or its
	 * database file with the journal files next to it. A location elsewhere is left on disk.
	 * @param kind the folder of that kind, {@code storages} or {@code databases}
	 * @param location the location of the storage or database
	 * @throws HttpException 500 if the location cannot be removed
	 */
	private static void removeLocation(String kind, String location)
	{
		if( location == null || location.isEmpty() ) return;
		Path area = Paths.get(Manager.of(Config.class).get(Api.class, "rootstorage").asString(), Manager.of(Config.class).get(Api.class, "storage").asString(), kind).toAbsolutePath().normalize();
		Path own = Paths.get(location).toAbsolutePath().normalize();
		if( !area.equals(own.getParent()) ) return;
		
		try
		{
			if( kind.equals("databases") )
			{
				// the journal files first: a journal left next to a new database of that name would be replayed
				for( String suffix : new String[] { "-wal", "-shm", "-journal", "" } )
					Files.deleteIfExists(Paths.get(own + suffix));
			}
			else if( Files.isDirectory(own, LinkOption.NOFOLLOW_LINKS) )
			{
				// the links inside are removed, never followed
				try( Stream<Path> walk = Files.walk(own) )
				{
					for( Path p : walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList()) )
						Files.deleteIfExists(p);
				}
			}
			else
			{
				// a location that is a link is removed as a link, its target untouched
				Files.deleteIfExists(own);
			}
		}
		catch(IOException | UncheckedIOException e)
		{
			Manager.of(Logger.class).warning(Api.class, e);
			throw new HttpException(500, "The location on disk could not be removed");
		}
	}

	/**
	 * Quotes a table or column name for the SQL dialect of a database, so that it is always read as a
	 * single identifier whatever characters it contains: backticks for MariaDB, double quotes for
	 * SQLite and PostgreSQL, the quote character itself being doubled.
	 * @param database the database
	 * @param identifier the table or column name
	 * @return the quoted identifier
	 * @throws HttpException 400 if the database type is not supported or the name is empty or contains a NUL character
	 */
	private static String quoteIdentifier(Database.Type database, String identifier)
	{
		String quote;
		if( database instanceof uniqorn.database.Mariadb.Type ) quote = "`";
		else if( database instanceof uniqorn.database.Sqlite.Type || database instanceof uniqorn.database.Pgsql.Type ) quote = "\"";
		else throw new HttpException(400, "Unsupported database type");
		
		if( identifier == null || identifier.isEmpty() || identifier.indexOf('\0') >= 0 )
			throw new HttpException(400, "Invalid identifier");
		return quote + identifier.replace(quote, quote + quote) + quote;
	}

	public static void register()
	{
		_Self.register();
		_System.register();
		_Workspace.register();
		_Endpoint.register();
		_Version.register();
		_Env.register();
		_Role.register();
		_Group.register();
		_User.register();
		_Storage.register();
		_Database.register();
		_Explorer.register();
		_App.register();
	}
	
	/**
	 * The bytes of a submitted text. A request body is read as octets, one char per byte, so a text is stored as
	 * those octets; a char above U+00FF only comes from a JSON escape, which gives characters: such a text is
	 * stored as UTF-8, since one byte per char cannot hold it.
	 * @param text the submitted text
	 * @return its bytes
	 */
	private static byte[] bytes(String text)
	{
		for( int i = 0; i < text.length(); i++ )
			if( text.charAt(i) > 0xFF ) return text.getBytes(StandardCharsets.UTF_8);
		return text.getBytes(StandardCharsets.ISO_8859_1);
	}
	
	// ========================================
	//
	// SELF
	//
	// ========================================
	
	private static class _Self
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type selfPassword = new Endpoint.Rest() { }
			.template()
			.summary("Change password")
			.description("This endpoint can be used to change the current user password. All user tokens are invalidated.")
			.add(new Parameter("current_password")
				.summary("Current password")
				.description("The current user password for verification")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("password")
				.summary("Password")
				.description("The new user password")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("mfa")
				.summary("Second factor")
				.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code, required when the user is enrolled with a second factor.")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(true)
				.max(4096))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
				if( provider == null ) throw new HttpException(500, "Security provider unavailable");

				// verify current password, throttled like a login so a stolen token cannot brute force it
				User.Type check = Manager.of(Security.class).authenticate(provider, Data.map().put("username", user.name()).put("password", data.asString("current_password")));
				if( !check.id().equals(user.id()) ) throw new HttpException(400, "Invalid current password");
				// a session token does not prove its holder has the second factor: the change asks for its proof too
				if( Multifactor.enrolled(user) )
				{
					if( !Manager.of(Security.class).confirm(user, data.get("mfa")) )
						throw new HttpException(400, "Invalid multifactor confirmation");
				}
				else Manager.of(Security.class).recordSuccessfulAuthentication(user.id());

				// leave and rejoin
				provider.leave(user);
				provider.join(Data.map().put("password", data.asString("password")).put("username", user.name()), user);
				
				// invalidate all tokens
				Manager.of(Security.class).clearTokens(user);
				Manager.of(Logger.class).audit(Security.class, "Password changed by {}", user.name());
				
				return Data.map().put("success", true);
			})
			.url(ROOT + "/self")
			.method("PATCH")
			;
			
		private static final Endpoint.Rest.Type selfReset = new Endpoint.Rest() { }
			.template()
			.summary("Remove a second factor")
			.description("Removes the named second factor of the current user; the proof of any of the user's second factors confirms the request.")
			.add(new Parameter("factor")
				.summary("Second factor")
				.description("The id of the second factor to remove, as listed in the factors of the current user.")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("mfa")
				.summary("Second factor")
				.description("The proof of any second factor of the user, a map such as {\"code\": \"123456\"} for its current code, required as proof of ownership when the user is enrolled with the named one.")
				.optional(true)
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.max(4096))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Multifactor.Type factor = Registry.of(Multifactor.class).get(data.asString("factor"));
				if( factor == null ) throw new HttpException(400, "Unknown second factor");
				// nothing to opt out of when the user is not enrolled with it; the proof of any factor of the user proves the ownership
				if( !factor.enrolled(user) ) return Data.map().put("success", true);
				if( !Manager.of(Security.class).confirm(user, data.get("mfa")) )
					throw new HttpException(400, "Second factor proof mismatch");

				factor.forget(user);
				Manager.of(Logger.class).audit(Security.class, "Second factor {} removed by {}", factor.id(), user.name());

				return Data.map().put("success", true);
			})
			.url(ROOT + "/self/mfa")
			.method("DELETE")
			;
	}
	
	// ========================================
	//
	// SYSTEM
	//
	// ========================================
	
	private static class _System
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type status = new Endpoint.Rest() { }
			.template()
			.summary("Instance status")
			.description("This endpoint returns the current limits and plan")
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				java.io.File disk = new java.io.File(Manager.of(Config.class).get(Api.class, "rootstorage").asString());
				
				Data info = Data.map()
					.put("plan", Manager.of(Config.class).get(Api.class, "plan"))
					.put("prefix", Manager.of(Config.class).get(Api.class, "prefix"))
					.put("limits", Data.list()
						.add(Data.map()
							.put("name", "disk")
							.put("max", disk.getTotalSpace())
							.put("current", disk.getTotalSpace() - disk.getFreeSpace()))
						.add(Data.map()
							.put("name", "workspaces")
							.put("max", Manager.of(Config.class).get(Api.class, "workspaces"))
							.put("current", Registry.of(Workspace.class).size()))
						.add(Data.map()
							.put("name", "endpoints")
							.put("max", Manager.of(Config.class).get(Api.class, "endpoints"))
							.put("current", Registry.of(uniqorn.Endpoint.class).size()))
						.add(Data.map()
							.put("name", "consumers")
							.put("max", Manager.of(Config.class).get(Api.class, "consumers"))
							.put("current", Registry.of(User.class).filter(u -> u.hasRole(Globals.ROLE_CONSUMER)).size()))
						.add(Data.map()
							.put("name", "users")
							.put("max", Manager.of(Config.class).get(Api.class, "users"))
							.put("current", Registry.of(User.class).filter(u -> !u.hasRole(Role.SUPERADMIN) && (u.hasRole(Globals.ROLE_CONTRIBUTOR) || u.hasRole(Globals.ROLE_MANAGER))).size()))
						.add(Data.map()
							.put("name", "groups")
							.put("max", Manager.of(Config.class).get(Api.class, "groups"))
							.put("current", Registry.of(Group.class).filter(g -> !g.internal()).size()))
						.add(Data.map()
							.put("name", "roles")
							.put("max", Manager.of(Config.class).get(Api.class, "roles"))
							.put("current", Registry.of(Role.class).filter(r -> !r.internal()).size()))
						.add(Data.map()
							.put("name", "storages")
							.put("max", Manager.of(Config.class).get(Api.class, "storages"))
							.put("current", Registry.of(Storage.class).filter(s -> s.type().startsWith("uniqorn.storage.")).size()))
						.add(Data.map()
							.put("name", "databases")
							.put("max", Manager.of(Config.class).get(Api.class, "databases"))
							.put("current", Registry.of(Database.class).filter(d -> d.type().startsWith("uniqorn.database.")).size()))
						.add(Data.map()
							.put("name", "env")
							.put("max", Manager.of(Config.class).get(Api.class, "env"))
							.put("current", Manager.of(Config.class).all(Api.class).keySet().stream().filter(key -> key.startsWith("env.")).count()))
						.add(Data.map()
							.put("name", "rate")
							.put("max", Manager.of(Config.class).get(Api.class, "rate").asLong() * Manager.of(Config.class).get(Api.class, "endpoints").asLong())
							.put("current", StreamSupport.stream(Registry.of(uniqorn.Endpoint.class).spliterator(), false).mapToLong(e -> e.counter().get()).sum()))
					);
				
				Data warnings = Data.list();
				int rate = Manager.of(Config.class).get(Api.class, "rate").asInt();
				for( uniqorn.Endpoint.Type e : Registry.of(uniqorn.Endpoint.class) )
				{
					if( e.counter().get() >= (rate * 0.8) )
					{
						warnings.add(Data.map()
							.put("type", "rate")
							.put("max", rate)
							.put("current", e.counter().get())
							.put("endpoint", e.id()));
					}
				}
				
				return info.put("warnings", warnings);
			})
			.url(ROOT + "/status")
			.method("GET")
			;
			
		private static final Endpoint.Websocket.Type logs = new Endpoint.Websocket() { }
			.template()
			.summary("Stream logs")
			.description("This endpoint sets the log level globally and opens a websocket to stream logs. "
				+ "Upon disconnect, the log level is reset to 1000 (SEVERE). "
				+ "This endpoint can be used by multiple users at the same time, but the log level reset will interfere with other active users.")
			.clearParameters()
			.add(new Parameter("level")
				.summary("Level")
				.description("Sets the log level globally")
				.format(Parameter.Format.NUMBER)
				.rule(Parameter.Rule.INTEGER)
				.optional(false))
			.create()
			.<Endpoint.Websocket.Type>cast()
			.before((data, user) ->
			{
				if( !user.hasRole(Globals.ROLE_CONTRIBUTOR) && !user.hasRole(Globals.ROLE_MANAGER) )
					throw new HttpException(403);
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				data.put("subscribe", "10000000-1500000000000000")
					.put("output", "data")
					.put("filter", "*/uniqorn.Api#");
				
				Manager.of(Config.class).set(Logger.class, "level", Math.max(0, data.asInt("level")));
			})
			.cleanup(() -> 
			{
				Manager.of(Config.class).set(Logger.class, "level", Logger.SEVERE);
			})
			.url("/api/ws/logs")
			.method("GET")
			;
			
		private static final Endpoint.Websocket.Type debug = new Endpoint.Websocket() { }
			.template()
			.summary("Stream debug info")
			.description("This endpoint opens a websocket to stream debug information. "
				+ "This endpoint can be used by multiple users at the same time without side effects.")
			.clearParameters()
			.add(new Parameter("filter")
				.summary("Filter")
				.description("The debug key filter to use. '#' means everything.")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue("#"))
			.create()
			.<Endpoint.Websocket.Type>cast()
			.before((data, user) ->
			{
				if( !user.hasRole(Globals.ROLE_CONTRIBUTOR) && !user.hasRole(Globals.ROLE_MANAGER) )
					throw new HttpException(403);
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				data.put("subscribe", "10000000-1400000000000000")
					.put("output", "data")
					.put("filter", data.asString("filter"));
			})
			.url("/api/ws/debug")
			.method("GET")
			;
	}
		
	// ========================================
	//
	// WORKSPACE
	//
	// ========================================
	
	private static class _Workspace
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type workspaceCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create a workspace")
			.description("This endpoint creates a workspace")
			.add(new Parameter("name")
				.summary("Name")
				.description("The workspace name")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( !Workspace.isName(data.asString("name")) )
					throw new HttpException(400, "Invalid workspace name. Only alphanumeric and '-_.' is allowed, except '.' and '..'");
				
				return locked(Workspace.class, () ->
				{
					if( Registry.of(Workspace.class).size() >= Manager.of(Config.class).get(Api.class, "workspaces").asInt() )
						throw new HttpException(429, "Maximum number of workspaces reached");
					
					if( Registry.of(Workspace.class).get(data.asString("name")) != null )
						throw new HttpException(400, "Duplicate workspace name");
					
					// the workspace folder is committed with its keep file, so that the workspace exists without any endpoint
					GitRepo.Type repo = repo();
					Bare.createFile(repo.store(), repo.root(), GitSync.src + "/" + data.asString("name") + "/" + GitSync.KEEP, new byte[0],
						user.displayName() + " <" + user.name() + ">", "Create workspace", null);
					Workspace.Type workspace = Factory.of(Workspace.class).get(Workspace.class).create()
						.name(data.asString("name"))
						.parameter("prefix", "/" + data.asString("name"));
					Manager.of(Logger.class).audit(Security.class, "Workspace {} created by {}", workspace.name(), user.name());
					
					return Data.map().put("id", workspace.id());
				});
			})
			.url(ROOT + "/workspace")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type workspaceUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update a workspace")
			.description("This endpoint updates a workspace")
			.add(new Parameter("id")
				.summary("Id")
				.description("The workspace id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("name")
				.summary("Name")
				.description("The workspace name")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(50))
			.add(new Parameter("message")
				.summary("Message")
				.description("The reason for this action")
				.format(Parameter.Format.TEXT)
				.max(8192)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( !Workspace.isName(data.asString("name")) )
					throw new HttpException(400, "Invalid workspace name. Only alphanumeric and '-_.' is allowed, except '.' and '..'");
				
				return locked(Workspace.class, () ->
				{
					Workspace.Type workspace = Registry.of(Workspace.class).get(data.asString("id"));
					if( workspace == null ) throw new HttpException(404, "Unknown workspace");
					
					if( Registry.of(Workspace.class).get(data.asString("name")) != null &&  Registry.of(Workspace.class).get(data.asString("name")) != workspace )
						throw new HttpException(400, "Duplicate workspace name");
					
					String oldPath = GitSync.src + "/" + workspace.name();
					String newPath = GitSync.src + "/" + data.asString("name");
					GitRepo.Type repo = repo();
					Bare.rename(repo.store(), repo.root(), oldPath, newPath, user.displayName() + " <" + user.name() + ">", data.isEmpty("message") ? "Rename workspace" : data.asString("message"), null);
					
					workspace.name(data.asString("name"));
					workspace.parameter("prefix", "/" + data.asString("name"));
					
					for( Tuple<Entity, Data> e : workspace.relations("endpoints") )
					{
						if( !(e.a instanceof uniqorn.Endpoint.Type) ) continue;
						 
						oldPath = e.a.valueOf("path").asString();
						newPath = GitSync.src + "/" + workspace.name() + "/" + Paths.get(oldPath).getFileName().toString();
						e.a.parameter("path", newPath);
					}
					Manager.of(Logger.class).audit(Security.class, "Workspace {} renamed to {} by {}", workspace.id(), workspace.name(), user.name());
					
					return Data.map().put("success", true);
				});
			})
			.url(ROOT + "/workspace/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type workspaceDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove a workspace")
			.description("This endpoint removes a workspace")
			.add(new Parameter("id")
				.summary("Id")
				.description("The workspace id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("message")
				.summary("Message")
				.description("The reason for this action")
				.format(Parameter.Format.TEXT)
				.max(8192)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				return locked(Workspace.class, () ->
				{
					Workspace.Type workspace = Registry.of(Workspace.class).get(data.asString("id"));
					if( workspace == null ) throw new HttpException(404, "Unknown workspace");
					
					GitRepo.Type repo = repo();
					Bare.remove(repo.store(), repo.root(),GitSync.src + "/" + workspace.name(), user.displayName() + " <" + user.name() + ">", data.isEmpty("message") ? "Remove workspace" : data.asString("message"), null);
					
					Registry.of(Workspace.class).remove(data.asString("id"));
					Manager.of(Logger.class).audit(Security.class, "Workspace {} deleted by {}", workspace.name(), user.name());
					return Data.map().put("success", true);
				});
			})
			.url(ROOT + "/workspace/{id}")
			.method("DELETE")
			;
		
		private static final Endpoint.Rest.Type workspaceList = new Endpoint.Rest() { }
			.template()
			.summary("List workspaces")
			.description("This endpoint lists all workspaces")
			.add(new Parameter("full")
				.summary("Full")
				.description("If true, returns the full listing of workspaces and their endpoints")
				.format(Parameter.Format.BOOLEAN)
				.rule(Parameter.Rule.BOOLEAN)
				.optional(true)
				.defaultValue(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				if( !data.asBool("full") )
				{
					Data list = Data.list();
					for( Workspace.Type w : Registry.of(Workspace.class) )
						list.add(Data.map().put("id", w.id()).put("name", w.name()).put("prefix", w.valueOf("prefix")));
					return list;
				}
				else
				{
					Data list = Data.map().put("prefix", Manager.of(Config.class).get(Api.class, "prefix"))
						.put("safecode", Manager.of(Config.class).get(Api.class, "safecode").asBool())
						.put("dedicated", Constants.DEDICATED_PLANS.contains(Manager.of(Config.class).get(Api.class, "plan").asString()));
					Data workspaces = Data.list();
					
					for( Workspace.Type w : Registry.of(Workspace.class) )
					{
						Data workspace = Data.map().put("id", w.id()).put("name", w.name()).put("prefix", w.valueOf("prefix"));
						Data endpoints = Data.list();
						
						for( Tuple<Entity, Data> e : w.relations("endpoints") )
						{
							if( e.a == null ) continue;
							Data endpoint = Data.map().put("id", e.a.id()).put("enabled", e.a.valueOf("enabled").asBool());
							Endpoint.Rest.Type r = e.a.<uniqorn.Endpoint.Type>cast().api() != null ? e.a.<uniqorn.Endpoint.Type>cast().api().api() : null;
							if( r == null )
								endpoint.put("method", null).put("path", null);
							else
								endpoint.put("method", r.method()).put("path", r.url());
							
							endpoints.add(endpoint);
						}
						
						workspace.put("endpoints", endpoints);
						workspaces.add(workspace);
					}
					
					return list.put("workspaces", workspaces);
				}
			})
			.url(ROOT + "/workspaces")
			.method("GET")
			;
		
		private static final Endpoint.Rest.Type workspaceDetails = new Endpoint.Rest() { }
			.template()
			.summary("Fetch workspace")
			.description("This endpoint fetches the details of a workspace")
			.add(new Parameter("id")
				.summary("Id")
				.description("The workspace id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Workspace.Type w = Registry.of(Workspace.class).get(data.asString("id"));
				if( w == null ) throw new HttpException(404, "Unknown workspace");
				
				Data endpoints = Data.list();
				for( Tuple<Entity, Data> e : w.relations("endpoints") )
					endpoints.add(e.a.export());
					
				return Data.map().put("id", w.id()).put("name", w.name()).put("prefix", w.valueOf("prefix")).put("endpoints", endpoints);
			})
			.url(ROOT + "/workspace/{id}")
			.method("GET")
			;
	}
	
	// ========================================
	//
	// ENDPOINT
	//
	// ========================================
	
	private static class _Endpoint
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type endpointCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create an endpoint")
			.description("This endpoint creates a custom endpoint")
			.add(new Parameter("workspace")
				.summary("Workspace")
				.description("The target workspace id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("code")
				.summary("code")
				.description("The head version code of the endpoint")
				.format(Parameter.Format.CODE)
				.optional(false)
				.max(1024*512))
			.add(new Parameter("message")
				.summary("Message")
				.description("The reason for this action")
				.format(Parameter.Format.TEXT)
				.max(8192)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				return locked(uniqorn.Endpoint.class, () ->
				{
					if( Registry.of(uniqorn.Endpoint.class).size() >= Manager.of(Config.class).get(Api.class, "endpoints").asInt() )
						throw new HttpException(429, "Maximum number of endpoints reached");
					Workspace.Type workspace = Registry.of(Workspace.class).get(data.asString("workspace"));
					if( workspace == null ) throw new HttpException(404, "Unknown workspace");
					
					
					String path = GitSync.src + "/" + workspace.name() + "/endpoint_" + System.nanoTime() + ".java";
					GitRepo.Type repo = repo();
					Bare.createFile(repo.store(), repo.root(),path, bytes(data.asString("code")), user.displayName() + " <" + user.name() + ">", data.isEmpty("message") ? "Create endpoint" : data.asString("message"), null);
					
					uniqorn.Endpoint.Type endpoint = Factory.of(uniqorn.Endpoint.class).get(uniqorn.Endpoint.class).create(Data.map().put("parameters", Data.map()
						.put("enabled", true)
						.put("path", path)
						.put("sha", "0")
						))
						.name("Git endpoint " + path)
						.<uniqorn.Endpoint.Type>cast();
					
					workspace.addRelation("endpoints", endpoint);
					
					Data result = Data.map().put("id", endpoint.id());
					try
					{
						endpoint.updateHead();
						result.put("error", null);
					}
					catch(Exception e)
					{
						result.put("error", (e instanceof HttpException ? ((HttpException)e).data : e.getMessage()));
					}
					Manager.of(Logger.class).audit(Security.class, "Endpoint {} created by {}, {}", path, user.name(), result.isNull("error") ? "deployed" : "not deployed");
					
					return result;
				});
			})
			.url(ROOT + "/endpoint")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type endpointUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update an endpoint")
			.description("This endpoint updates the head version of an endpoint and/or relocate the endpoint in a workspace (if provided)")
			.add(new Parameter("id")
				.summary("Id")
				.description("The endpoint id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("workspace")
				.summary("Workspace")
				.description("The target workspace id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(true))
			.add(new Parameter("code")
				.summary("Code")
				.description("The head version code of the endpoint")
				.format(Parameter.Format.CODE)
				.optional(true)
				.max(1024*512))
			.add(new Parameter("enabled")
				.summary("Enabled")
				.description("The whether or not this endpoint is enabled")
				.format(Parameter.Format.BOOLEAN)
				.rule(Parameter.Rule.BOOLEAN)
				.optional(true))
			.add(new Parameter("message")
				.summary("Message")
				.description("The reason for this action")
				.format(Parameter.Format.TEXT)
				.max(8192)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				return locked(uniqorn.Endpoint.class, () ->
				{
					uniqorn.Endpoint.Type e = Registry.of(uniqorn.Endpoint.class).get(data.asString("id"));
					if( e == null || !(e instanceof uniqorn.Endpoint.Type)) throw new HttpException(404, "Unknown endpoint");
				
					GitRepo.Type repo = repo();
				
					if( !data.isEmpty("workspace") )
					{
						Workspace.Type target = Registry.of(Workspace.class).get(data.asString("workspace"));
						if( target == null ) throw new HttpException(404, "Unknown workspace");
						if( !target.hasRelation("endpoints", e) )
						{
							List<Workspace.Type> sources = new ArrayList<>();
							for( Workspace.Type w : Registry.of(Workspace.class) )
								if( w.hasRelation("endpoints", e) )
								{
									w.removeRelation("endpoints", e);
									sources.add(w);
								}
							target.addRelation("endpoints", e);
						
							String oldPath = e.valueOf("path").asString();
							String newPath = GitSync.src + "/" + target.name() + "/" + Paths.get(oldPath).getFileName().toString();
							Bare.rename(repo.store(), repo.root(), oldPath, newPath, user.displayName() + " <" + user.name() + ">", data.isEmpty("message") ? "Move endpoint" : data.asString("message"), null);
							e.parameter("path", newPath);
							// the workspace left without an endpoint exists only with its keep file
							for( Workspace.Type w : sources ) GitSync.prune(w);
						}
					}
				
					if( !data.isEmpty("enabled") && e.valueOf("enabled").asBool() != data.asBool("enabled") )
					{
						e.parameter("enabled", data.get("enabled"));
						String path = e.<uniqorn.Endpoint.Type>cast().fullPath();
						String state = data.asBool("enabled") ? "enabled" : "disabled";
						if( path.isBlank() )
							Manager.of(Logger.class).config(Api.class, "Endpoint with source {} (not deployed) state changed to {}", e.valueOf("path"), state);
						else
							Manager.of(Logger.class).config(Api.class, "Endpoint {} state changed to {}", path, state);
					}
				
					if( !data.isEmpty("code") )
					{
						Bare.createFile(repo.store(), repo.root(), e.valueOf("path").asString(), bytes(data.asString("code")), user.displayName() + " <" + user.name() + ">", data.isEmpty("message") ? "Update endpoint" : data.asString("message"), null);
						e.updateHead();
					}
					Manager.of(Logger.class).audit(Security.class, "Endpoint {} updated by {}", e.valueOf("path").asString(), user.name());
				
					return Data.map().put("success", true);
				});
			})
			.url(ROOT + "/endpoint/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type endpointDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove an endpoint")
			.description("This endpoint removes a custom endpoint")
			.add(new Parameter("id")
				.summary("Id")
				.description("The endpoint id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("message")
				.summary("Message")
				.description("The reason for this action")
				.format(Parameter.Format.TEXT)
				.max(8192)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				return locked(uniqorn.Endpoint.class, () ->
				{
					uniqorn.Endpoint.Type e = Registry.of(uniqorn.Endpoint.class).get(data.asString("id"));
					if( e == null || !(e instanceof uniqorn.Endpoint.Type) ) throw new HttpException(404, "Unknown endpoint");
					
					GitRepo.Type repo = repo();
					Bare.remove(repo.store(), repo.root(), e.valueOf("path").asString(), user.displayName() + " <" + user.name() + ">", data.isEmpty("message") ? "Remove endpoint" : data.asString("message"), null);
					List<Workspace.Type> sources = new ArrayList<>();
					for( Workspace.Type w : Registry.of(Workspace.class) )
						if( w.hasRelation("endpoints", e) )
						{
							w.removeRelation("endpoints", e);
							sources.add(w);
						}
					Registry.of(uniqorn.Endpoint.class).remove(e);
					// the workspace left without an endpoint exists only with its keep file
					for( Workspace.Type w : sources ) GitSync.prune(w);
					Manager.of(Logger.class).audit(Security.class, "Endpoint {} deleted by {}", e.valueOf("path").asString(), user.name());
					return Data.map().put("success", true);
				});
			})
			.url(ROOT + "/endpoint/{id}")
			.method("DELETE")
			;
		
		private static final Endpoint.Rest.Type endpointList = new Endpoint.Rest() { }
			.template()
			.summary("List endpoints")
			.description("This endpoint lists all custom endpoints, eventually in the specified workspace")
			.add(new Parameter("workspace")
				.summary("Workspace")
				.description("Limit results to the specified workspace")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Data list = Data.list();
				
				if( !data.isEmpty("workspace") )
				{
					Workspace.Type w = Registry.of(Workspace.class).get(data.asString("workspace"));
					if( w == null ) throw new HttpException(404, "Unknown workspace");
					
					for( Tuple<Entity, Data> e : w.relations("endpoints") )
						if( e.a != null )
							list.add(e.a.export());
				}
				else
				{
					for( uniqorn.Endpoint.Type e : Registry.of(uniqorn.Endpoint.class) )
						list.add(e.export());
				}
				
				return list;
			})
			.url(ROOT + "/endpoints")
			.method("GET")
			;
		
		private static final Endpoint.Rest.Type endpointDetails = new Endpoint.Rest() { }
			.template()
			.summary("Fetch endpoint")
			.description("This endpoint fetches the details of an endpoint, with its most recent versions, newest first")
			.add(new Parameter("id")
				.summary("Id")
				.description("The endpoint id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				uniqorn.Endpoint.Type e = Registry.of(uniqorn.Endpoint.class).get(data.asString("id"));
				if( e == null || !(e instanceof uniqorn.Endpoint.Type) ) throw new HttpException(404, "Unknown endpoint");
				
				Data endpoint = Data.map().put("id", e.id()).put("enabled", e.valueOf("enabled").asBool());
				
				GitRepo.Type repo = repo();
				endpoint.put("head", Data.map()
					.put("id", e.valueOf("sha").asString())
					.put("code", Bare.object(repo.store(), repo.root(),e.valueOf("sha").asString()).b)
					);
				
				Api a = e.<uniqorn.Endpoint.Type>cast().api();
				Endpoint.Rest.Type r = a != null ? a.api() : null;
				if( r == null )
				{
					endpoint
						.put("method", null)
						.put("path", null)
						.put("summary", null)
						.put("description", null)
						.put("returns", null)
						.put("parameters", Data.map());
				}
				else
				{
					endpoint
						.put("method", r.method())
						.put("path", r.url())
						.put("summary", a.apitemplate().summary())
						.put("description", a.apitemplate().description())
						.put("returns", a.apitemplate().returns())
						.put("parameters", a.apitemplate().parameters().stream().collect(Collectors.toMap(Parameter::name, p -> p.description() != null ? p.description() : "")));
				}
				
				Data versions = Data.list();
				Bare.history(repo.store(), repo.root(), null, e.valueOf("path").asString(), VERSIONS).forEach((h) ->
				{
					versions.add(Data.map()
						.put("author", h.a)
						.put("date", h.b)
						.put("message", h.c)
						.put("id", h.d)
						);
				});
				endpoint.put("versions", versions);
					
				return endpoint;
			})
			.url(ROOT + "/endpoint/{id}")
			.method("GET")
			;
	}
	
	// ========================================
	//
	// VERSION
	//
	// ========================================
	
	private static class _Version
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type versionList = new Endpoint.Rest() { }
			.template()
			.summary("List versions")
			.description("This endpoint lists the most recent versions of an endpoint, newest first. Older versions are read with a git client.")
			.add(new Parameter("endpoint")
				.summary("Endpoint")
				.description("The endpoint id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				uniqorn.Endpoint.Type e = Registry.of(uniqorn.Endpoint.class).get(data.asString("endpoint"));
				if( e == null || !(e instanceof uniqorn.Endpoint.Type) ) throw new HttpException(404, "Unknown endpoint");
				
				Data versions = Data.list();
				GitRepo.Type repo = repo();
				Bare.history(repo.store(), repo.root(), null, e.valueOf("path").asString(), VERSIONS).forEach((h) ->
				{
					versions.add(Data.map()
						.put("author", h.a)
						.put("date", h.b)
						.put("message", h.c)
						.put("id", h.d)
						);
				});
					
				return versions;
			})
			.url(ROOT + "/endpoint/{endpoint}/versions")
			.method("GET")
			;
			
		private static final Endpoint.Rest.Type versionDetail = new Endpoint.Rest() { }
			.template()
			.summary("Fetch versions")
			.description("This endpoint returns the code of one of the versions the version list of an endpoint gives.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The version id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ALPHANUM)
				.optional(false))
			.add(new Parameter("endpoint")
				.summary("Endpoint")
				.description("The endpoint id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				uniqorn.Endpoint.Type e = Registry.of(uniqorn.Endpoint.class).get(data.asString("endpoint"));
				if( e == null || !(e instanceof uniqorn.Endpoint.Type) ) throw new HttpException(404, "Unknown endpoint");
				
				Quadruple<String, Long, String, String> version = null;
				GitRepo.Type repo = repo();
				for( Quadruple<String, Long, String, String> h : Bare.history(repo.store(), repo.root(), null, e.valueOf("path").asString(), VERSIONS) )
				{
					if( h.d.equals(data.asString("id")) )
					{
						version = h;
						break;
					}
				}
				if( version == null ) throw new HttpException(404, "Unknown version");
				
				return Data.map()
					.put("author", version.a)
					.put("date", version.b)
					.put("message", version.c)
					.put("id", version.d)
					.put("code", Bare.object(repo.store(), repo.root(),version.d).b);
			})
			.url(ROOT + "/endpoint/{endpoint}/version/{id}")
			.method("GET")
			;
	}
	
	// ========================================
	//
	// ENV
	//
	// ========================================
	
	private static class _Env
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type envList = new Endpoint.Rest() { }
			.template()
			.summary("List environment parameter")
			.description("This endpoint lists all environment parameters")
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Data list = Data.list();
				for( Map.Entry<String, Data> c : Manager.of(Config.class).all(Api.class).entrySet() )
				{
					if( !c.getKey().startsWith("env.") ) continue;
					list.add(Data.map()
						.put("name", c.getKey().substring(4))
						.put("value", c.getValue())
						.put("description", Manager.of(Config.class).definition(Api.class, c.getKey()).description()));
				}
				return list;
			})
			.url(ROOT + "/env")
			.method("GET")
			;
		
		private static final Endpoint.Rest.Type envSet = new Endpoint.Rest() { }
			.template()
			.summary("Set environment parameter")
			.description("This endpoint sets the value of an environment parameter")
			.add(new Parameter("name")
				.summary("Name")
				.description("The environment parameter name")
				.format(Parameter.Format.TEXT)
				.rule("0123456789abcdefghijklmnopqrstuvwxyz.")
				.optional(false).min(1).max(50))
			.add(new Parameter("description")
				.summary("Description")
				.description("The environment parameter description")
				.format(Parameter.Format.TEXT)
				.optional(true).max(2048))
			.add(new Parameter("value")
				.summary("Value")
				.description("The environment parameter value")
				.format(Parameter.Format.TEXT)
				.max(20000))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(Api.class)
				{
					if( !Manager.of(Config.class).contains(Api.class, "env." + data.asString("name")) )
					{
						long count = Manager.of(Config.class).all(Api.class).keySet().stream().filter(key -> key.startsWith("env.")).count();
						if( count >= Manager.of(Config.class).get(Api.class, "env").asLong() )
							throw new HttpException(429, "Too many env parameters");
					}
					
					String key = "env." + data.asString("name");
					Parameter existing = Manager.of(Config.class).definition(Api.class, key);
					declareEnv(key, !data.isEmpty("description") ? data.asString("description") : existing != null ? existing.description() : "");
					Manager.of(Config.class).set(Api.class, key, data.get("value"));
					// the key only: a value may be a secret
					Manager.of(Logger.class).audit(Security.class, "Env {} set by {}", data.asString("name"), user.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/env/{name}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type envDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove environment parameter")
			.description("This endpoint removes an environment parameter")
			.add(new Parameter("name")
				.summary("Name")
				.description("The environment parameter name")
				.format(Parameter.Format.TEXT)
				.rule("0123456789abcdefghijklmnopqrstuvwxyz.")
				.optional(false).min(1).max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(Api.class)
				{
					Manager.of(Config.class).remove(Api.class, "env." + data.asString("name"));
					Manager.of(Logger.class).audit(Security.class, "Env {} removed by {}", data.asString("name"), user.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/env/{name}")
			.method("DELETE")
			;
	}
	
	// ========================================
	//
	// ROLE
	//
	// ========================================
	
	private static class _Role
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type roleList = new Endpoint.Rest() { }
			.template()
			.summary("List roles")
			.description("This endpoint lists all security roles")
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Data list = Data.list();
				for( Role.Type r : Registry.of(Role.class) )
					if( !r.internal() )
						list.add(r.export());
				return list;
			})
			.url(ROOT + "/roles")
			.method("GET")
			;
			
		private static final Endpoint.Rest.Type roleDetails = new Endpoint.Rest() { }
			.template()
			.summary("Role details")
			.description("This endpoint returns the role name and all concerned consumer users")
			.add(new Parameter("id")
				.summary("Id")
				.description("The role id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Role.Type role = Registry.of(Role.class).get(data.asString("id"));
				if( role == null || role.internal() ) throw new HttpException(404, "Unknown role");
				
				Data list = Data.list();
				for( User.Type u : Registry.of(User.class) )
					if( u.hasRole(Globals.ROLE_CONSUMER) && u.hasRole(role) )
						list.add(Data.map().put("name", u.displayName()).put("id", u.id()));
				return Data.map().put("name", role.name()).put("users", list);
			})
			.url(ROOT + "/role/{id}")
			.method("GET")
			;
	}
	
	// ========================================
	//
	// GROUP
	//
	// ========================================
	
	private static class _Group
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type groupList = new Endpoint.Rest() { }
			.template()
			.summary("List groups")
			.description("This endpoint lists all security groups")
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Data list = Data.list();
				for( Group.Type g : Registry.of(Group.class) )
					if( !g.internal() )
						list.add(g.export());
				return list;
			})
			.url(ROOT + "/groups")
			.method("GET")
			;
		
		private static final Endpoint.Rest.Type groupDetails = new Endpoint.Rest() { }
			.template()
			.summary("Group details")
			.description("This endpoint returns the group name and all concerned consumer users")
			.add(new Parameter("id")
				.summary("Id")
				.description("The group id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Group.Type group = Registry.of(Group.class).get(data.asString("id"));
				if( group == null || group.internal() ) throw new HttpException(404, "Unknown group");
				
				Data list = Data.list();
				for( User.Type u : Registry.of(User.class) )
					if( u.hasRole(Globals.ROLE_CONSUMER) && u.isMemberOf(group) )
						list.add(Data.map().put("name", u.displayName()).put("id", u.id()));
				return Data.map().put("name", group.name()).put("users", list);
			})
			.url(ROOT + "/group/{id}")
			.method("GET")
			;
	}
	
	// ========================================
	//
	// USER
	//
	// ========================================
	
	private static class _User
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type userList = new Endpoint.Rest() { }
			.template()
			.summary("List users")
			.description("This endpoint lists all security users")
			.add(new Parameter("type")
				.summary("Type")
				.description("The user type")
				.format(Parameter.Format.TEXT)
				.rule((v) -> v.isEmpty() || v.equals("consumer") || v.equals("manager") || v.equals("contributor") )
				.values("consumer", "manager", "contributor")
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, currentUser) ->
			{
				// force consumers for Contributor users. Manager users can choose.
				if( currentUser.hasRole(Globals.ROLE_CONTRIBUTOR) )
					data.put("type", "consumer");
					
				Data list = Data.list();
				for( User.Type u : Registry.of(User.class) )
				{
					if( u.internal() ) continue;
					if( u.hasRole(Role.SUPERADMIN) ) continue;
					Data current = Data.map()
						.put("id", u.id())
						.put("name", u.displayName())
						.put("login", u.name())
						.put("type", 
							u.hasRole(Globals.ROLE_CONSUMER) ? "consumer" :
							u.hasRole(Globals.ROLE_CONTRIBUTOR) ? "contributor" : 
							u.hasRole(Globals.ROLE_MANAGER) ? "manager" : null);
					
					if( data.isEmpty("type") )
					{
						if( u.hasRole(Globals.ROLE_CONSUMER) || u.hasRole(Globals.ROLE_MANAGER) || u.hasRole(Globals.ROLE_CONTRIBUTOR) )
							list.add(current);
					}
					else if( data.asString("type").equals("consumer") )
					{
						if( u.hasRole(Globals.ROLE_CONSUMER) )
							list.add(current);
					}
					else if( data.asString("type").equals("manager") )
					{
						if( u.hasRole(Globals.ROLE_MANAGER) )
							list.add(current);
					}
					else if( data.asString("type").equals("contributor") )
					{
						if( u.hasRole(Globals.ROLE_CONTRIBUTOR) )
							list.add(current);
					}
				}
				
				return list;
			})
			.url(ROOT + "/users")
			.method("GET")
			;
		
		private static final Endpoint.Rest.Type userDetails = new Endpoint.Rest() { }
			.template()
			.summary("User details")
			.description("This endpoint returns the user name, login, type and all tags, groups, and roles")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, currentUser) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() ) throw new HttpException(404, "Unknown user");
					
					// Contributor users can only see Consumers
					if( currentUser.hasRole(Globals.ROLE_CONTRIBUTOR) && !user.hasRole(Globals.ROLE_CONSUMER) )
						throw new HttpException(404, "Unknown user");
					
					Data roles = Data.list();
					for( Tuple<Entity, Data> r : user.relations("roles") )
					{
						if( r.a != null && !r.a.internal() )
							roles.add(Data.map().put("name", r.a.name()).put("id", r.a.id()));
					}
					
					Data groups = Data.list();
					for( Tuple<Entity, Data> g : user.relations("groups") )
					{
						if( g.a != null && !g.a.internal()  )
							groups.add(Data.map().put("name", g.a.name()).put("id", g.a.id()));
					}
					
					return Data.map()
						.put("id", user.id())
						.put("name", user.displayName())
						.put("login", user.name())
						.put("type", 
							user.hasRole(Globals.ROLE_CONSUMER) ? "consumer" :
							user.hasRole(Globals.ROLE_CONTRIBUTOR) ? "contributor" : 
							user.hasRole(Globals.ROLE_MANAGER) ? "manager" : null)
						.put("roles", roles)
						.put("groups", groups)
						.put("tags", user.hasRole(Globals.ROLE_CONSUMER) ? user.valueOf("attributes") : Data.map())
						;
				}
			})
			.url(ROOT + "/user/{id}")
			.method("GET")
			;
	}
	
	// ========================================
	//
	// APP (OIDC public client registration)
	//
	// ========================================

	private static class _App
	{
		private static void register() { }

		/**
		 * Looks up one of the OIDC broker's admin app-registration endpoints and invokes it in-process.
		 * The in-process call is not subject to the broker's superadmin http policy, so access here is
		 * governed by the contributor policy that already gates this endpoint.
		 * @param signature the target endpoint registry name, e.g. "GET /api/admin/oidc/app"
		 * @param params the parameters to forward to the broker endpoint
		 * @param user the calling user, forwarded for completeness
		 * @return the broker endpoint response
		 * @throws HttpException 503 when the broker is not present, or the broker's own error otherwise
		 */
		private static Data broker(String signature, Data params, User.Type user)
		{
			aeonics.http.Endpoint.Type ep = Registry.of(aeonics.http.Endpoint.class).get(signature);
			if( ep == null ) throw new HttpException(503, "Login broker unavailable");
			try { return ep.<aeonics.http.Endpoint.Rest.Type>cast().process(params, user, null); }
			catch(HttpException e) { throw e; }
			catch(Exception e) { throw new HttpException(500, e); }
		}

		private static final Endpoint.Rest.Type appList = new Endpoint.Rest() { }
			.template()
			.summary("List client apps")
			.description("This endpoint lists the frontend client applications registered against the login broker, excluding the instance panel itself.")
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Data apps = _App.broker("GET /api/admin/oidc/app", Data.map(), user);
				Data list = Data.list();
				for( Data app : apps )
				{
					if( Constants.PANEL_CLIENT_ID.equals(app.asString("client_id")) ) continue;
					list.add(Data.map()
						.put("client_id", app.asString("client_id"))
						.put("redirect_uri", app.asString("redirect_uri"))
						.put("name", app.asString("name")));
				}
				return list;
			})
			.url(ROOT + "/oidc/app")
			.method("GET")
			;

		private static final Endpoint.Rest.Type appCreate = new Endpoint.Rest() { }
			.template()
			.summary("Register a client app")
			.description("This endpoint registers a frontend client application that uses the login broker as a PKCE public client. A client_id is generated and returned.")
			.add(new Parameter("name")
				.summary("Name")
				.description("A human readable name for the application")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.min(1).max(100))
			.add(new Parameter("redirect_uri")
				.summary("Redirect URI")
				.description("The redirect URI that will receive the authorization code. Either a full http(s) URL, or a single leading-slash path for an instance-local app.")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.min(2).max(512))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( data.asString("redirect_uri").equals("/panel") )
					throw new HttpException(400, "The /panel app is built-in and cannot be registered");
				
				// client_id intentionally omitted so the broker generates a fresh one
				Data result = _App.broker("POST /api/admin/oidc/app", Data.map()
					.put("redirect_uri", data.asString("redirect_uri"))
					.put("name", data.asString("name")), user);
				return Data.map()
					.put("client_id", result.asString("client_id"))
					.put("redirect_uri", result.asString("redirect_uri"));
			})
			.url(ROOT + "/oidc/app")
			.method("POST")
			;

		private static final Endpoint.Rest.Type appDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove a client app")
			.description("This endpoint removes a registered frontend client application. The instance panel application cannot be removed.")
			.add(new Parameter("client_id")
				.summary("Client id")
				.description("The id of the application to remove")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ALPHANUM)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( Constants.PANEL_CLIENT_ID.equals(data.asString("client_id")) )
					throw new HttpException(400, "Cannot remove the instance panel application");
				_App.broker("DELETE /api/admin/oidc/app", Data.map().put("client_id", data.asString("client_id")), user);
				return Data.map().put("success", true);
			})
			.url(ROOT + "/oidc/app/{client_id}")
			.method("DELETE")
			;
	}

	// ========================================
	//
	// STORAGE
	//
	// ========================================

	private static class _Storage
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type storageList = new Endpoint.Rest() { }
			.template()
			.summary("List storages")
			.description("This endpoint lists all storage spaces")
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Data list = Data.list();
				for( Storage.Type s : Registry.of(Storage.class) )
				{
					if( !s.type().startsWith("uniqorn.storage.") )
						continue;
					
					list.add(s.export());
				}
				return list;
			})
			.url(ROOT + "/storages")
			.method("GET")
			;
			
		private static final Endpoint.Rest.Type storageCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create storage")
			.description("This endpoint creates a new storage")
			.add(new Parameter("name")
				.summary("Name")
				.description("The storage name")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(50))
			.add(new Parameter("type")
				.summary("Type")
				.description("The storage type")
				.format(Parameter.Format.TEXT)
				.rule((v) -> Constants.STORAGES.containsKey(v))
				.values(Constants.STORAGES.keySet().toArray(new String[Constants.STORAGES.size()]))
				.optional(false))
			.add(new Parameter("parameters")
				.summary("Parameters")
				.description("The specific storage parameters for the selected type. A file storage takes none: its folder is derived from its name.")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Class<? extends Storage> c = Constants.STORAGES.get(data.asString("type"));
				if( c == null )
					throw new HttpException(400, "Storage type not available");
				
				Data parameters = data.isMap("parameters") ? data.get("parameters") : Data.map();
				String root = data.asString("type").equals("file") ? location("storages", data.asString("name"), "") : null;
				if( root != null ) parameters.put("root", root);
				
				synchronized(_Storage.class)
				{
					if( Registry.of(Storage.class).filter(s -> s.type().startsWith("uniqorn.storage.")).size() >= Manager.of(Config.class).get(Api.class, "storages").asInt() )
						throw new HttpException(429, "Maximum number of storages reached");
					
					if( Registry.of(Storage.class).get(data.asString("name")) != null )
						throw new HttpException(400, "Duplicate storage name");
					
					// a storage renamed keeps its folder: a new one with its former name would share it
					if( root != null && !Registry.of(Storage.class).filter(s -> s.type().startsWith("uniqorn.storage.") && root.equalsIgnoreCase(s.valueOf("root").asString())).isEmpty() )
						throw new HttpException(400, "That name was used by a storage that was renamed, its folder is still in use");
					
					Storage.Type s;
					try { s = Factory.of(Storage.class).get(c).create(Data.map().put("parameters", parameters)); }
					catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage() == null ? "Invalid parameters" : e.getMessage()); }
					s.name(data.asString("name"));
					Manager.of(Logger.class).audit(Security.class, "Storage {} created by {}", s.name(), user.name());
					
					return Data.map().put("id", s.id());
				}
			})
			.url(ROOT + "/storage")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type storageUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update storage")
			.description("This endpoint renames a storage. Storages cannot be reconfigured because of side effects, delete and create a new one if needed.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The storage id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("name")
				.summary("Name")
				.description("The storage name")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( data.asString("id").equals(Constants.LOCAL_STORAGE) )
					throw new HttpException(400, "Cannot update default local storage");
				if( data.asString("id").equals(Constants.APP_STORAGE) )
					throw new HttpException(400, "Cannot update app storage");
				
				synchronized(_Storage.class)
				{
					Storage.Type s = Registry.of(Storage.class).get(data.asString("id"));
					if( s == null || !s.type().startsWith("uniqorn.storage.") ) throw new HttpException(404, "Unknown storage");
					
					if( !data.isEmpty("name") )
					{
						if( Registry.of(Storage.class).get(data.asString("name")) != null && Registry.of(Storage.class).get(data.asString("name")) != s )
							throw new HttpException(400, "Duplicate storage name");
						s.name(data.asString("name"));
					}
					Manager.of(Logger.class).audit(Security.class, "Storage {} updated by {}", s.id(), user.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/storage/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type storageDelete = new Endpoint.Rest() { }
			.template()
			.summary("Delete storage")
			.description("This endpoint removes a storage. A file storage also removes its folder and everything in it from disk.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The storage id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( data.asString("id").equals(Constants.LOCAL_STORAGE) )
					throw new HttpException(400, "Cannot remove default local storage");
				if( data.asString("id").equals(Constants.APP_STORAGE) )
					throw new HttpException(400, "Cannot remove app storage");
					
				synchronized(_Storage.class)
				{
					Storage.Type s = Registry.of(Storage.class).get(data.asString("id"));
					if( s == null || !s.type().startsWith("uniqorn.storage.") ) throw new HttpException(404, "Unknown storage");
					
					// a storage bound to its own folder takes it along; removed first, so a failure keeps the storage
					if( s.type().equals("uniqorn.storage.file") ) removeLocation("storages", s.valueOf("root").asString());
					Registry.of(Storage.class).remove(data.asString("id"));
					Manager.of(Logger.class).audit(Security.class, "Storage {} deleted by {}", s.name(), user.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/storage/{id}")
			.method("DELETE")
			;
	}
	
	// ========================================
	//
	// DATABASE
	//
	// ========================================
	
	private static class _Database
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type databaseList = new Endpoint.Rest() { }
			.template()
			.summary("List databases")
			.description("This endpoint lists all database connections")
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Data list = Data.list();
				for( Database.Type d : Registry.of(Database.class) )
				{
					if( !d.type().startsWith("uniqorn.database.") )
						continue;
					
					list.add(d.export());
				}
				return list;
			})
			.url(ROOT + "/databases")
			.method("GET")
			;
			
		private static final Endpoint.Rest.Type databaseCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create database")
			.description("This endpoint creates a new database")
			.add(new Parameter("name")
				.summary("Name")
				.description("The database name")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(50))
			.add(new Parameter("type")
				.summary("Type")
				.description("The database type")
				.format(Parameter.Format.TEXT)
				.rule((v) -> Constants.DATABASES.containsKey(v))
				.values(Constants.DATABASES.keySet().toArray(new String[Constants.DATABASES.size()]))
				.optional(false))
			.add(new Parameter("parameters")
				.summary("Parameters")
				.description("The specific database parameters for the selected type. A sqlite database takes none: its file is derived from its name.")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Class<? extends Database> c = Constants.DATABASES.get(data.asString("type"));
				if( c == null )
					throw new HttpException(400, "Database type not available");
				
				Data parameters = data.isMap("parameters") ? data.get("parameters") : Data.map();
				String path = data.asString("type").equals("sqlite") ? location("databases", data.asString("name"), ".db") : null;
				if( path != null ) parameters.put("path", path);
				
				synchronized(_Database.class)
				{

					if( Registry.of(Database.class).filter(d -> d.type().startsWith("uniqorn.database.")).size() >= Manager.of(Config.class).get(Api.class, "databases").asInt() )
						throw new HttpException(429, "Maximum number of databases reached");
					
					if( Registry.of(Database.class).get(data.asString("name")) != null )
						throw new HttpException(400, "Duplicate database name");
					
					// a database renamed keeps its file: a new one with its former name would share it
					if( path != null && !Registry.of(Database.class).filter(d -> d.type().startsWith("uniqorn.database.") && path.equalsIgnoreCase(d.valueOf("path").asString())).isEmpty() )
						throw new HttpException(400, "That name was used by a database that was renamed, its file is still in use");
					
					Database.Type d;
					try { d = Factory.of(Database.class).get(c).create(Data.map().put("parameters", parameters)); }
					catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage() == null ? "Invalid parameters" : e.getMessage()); }
					d.name(data.asString("name"));
					Manager.of(Logger.class).audit(Security.class, "Database {} created by {}", d.name(), user.name());
					
					return Data.map().put("id", d.id());
				}
			})
			.url(ROOT + "/database")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type databaseUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update database")
			.description("This endpoint renames a database. Databases cannot be reconfigured because of side effects, delete and create a new one if needed.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("name")
				.summary("Name")
				.description("The database name")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( data.asString("id").equals(Constants.LOCAL_DATABASE) )
					throw new HttpException(400, "Cannot update default local database");
				
				synchronized(_Database.class)
				{
					Database.Type d = Registry.of(Database.class).get(data.asString("id"));
					if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");
					
					if( !data.isEmpty("name") )
					{
						if( Registry.of(Database.class).get(data.asString("name")) != null && Registry.of(Database.class).get(data.asString("name")) != d )
							throw new HttpException(400, "Duplicate database name");
						d.name(data.asString("name"));
					}
					Manager.of(Logger.class).audit(Security.class, "Database {} updated by {}", d.id(), user.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/database/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type databaseDelete = new Endpoint.Rest() { }
			.template()
			.summary("Delete database")
			.description("This endpoint removes a database. A sqlite database also removes its database file from disk.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( data.asString("id").equals(Constants.LOCAL_DATABASE) )
					throw new HttpException(400, "Cannot remove default local database");
				
				synchronized(_Database.class)
				{
					Database.Type d = Registry.of(Database.class).get(data.asString("id"));
					if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");
					
					// a database bound to its own file takes it along: its connections closed first, so that none
					// recreates the file or later removes the journal of a new database of that name
					if( d.type().equals("uniqorn.database.sqlite") )
					{
						d.close(true);
						removeLocation("databases", d.valueOf("path").asString());
					}
					Registry.of(Database.class).remove(data.asString("id"));
					Manager.of(Logger.class).audit(Security.class, "Database {} deleted by {}", d.name(), user.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/database/{id}")
			.method("DELETE")
			;
	}

	// ========================================
	//
	// EXPLORER
	//
	// ========================================

	private static class _Explorer
	{
		private static void register() { }

		// --- Storage browsing ---

		private static final Endpoint.Rest.Type storageTree = new Endpoint.Rest() { }
			.template()
			.summary("Browse storage tree")
			.description("This endpoint lists the contents of a storage directory")
			.add(new Parameter("id")
				.summary("Id")
				.description("The storage id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("path")
				.summary("Path")
				.description("The directory path to list")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.defaultValue(""))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Storage.Type s = Registry.of(Storage.class).get(data.asString("id"));
				if( s == null || !s.type().startsWith("uniqorn.storage.") ) throw new HttpException(404, "Unknown storage");

				Collection<String> entries = s.tree(storagePath(data.asString("path")));
				Data list = Data.list();
				for( String entry : entries )
				{
					list.add(entry);
				}
				return list;
			})
			.url(ROOT + "/storage/{id}/tree")
			.method("GET")
			;

		private static final Endpoint.Rest.Type storageFileGet = new Endpoint.Rest() { }
			.template()
			.summary("Get storage file")
			.description("This endpoint downloads a file from a storage")
			.add(new Parameter("id")
				.summary("Id")
				.description("The storage id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("path")
				.summary("Path")
				.description("The file path")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Storage.Type s = Registry.of(Storage.class).get(data.asString("id"));
				if( s == null || !s.type().startsWith("uniqorn.storage.") ) throw new HttpException(404, "Unknown storage");

				String normalized = storagePath(data.asString("path"));
				byte[] bytes = s.get(normalized);
				if( bytes == null ) throw new HttpException(404, "File not found");

				String filename = normalized.contains("/") ? normalized.substring(normalized.lastIndexOf('/') + 1) : normalized;
				filename = filename.replaceAll("[\"\\\\\\r\\n]", "_");
				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 200)
					.put("body", new String(bytes, StandardCharsets.ISO_8859_1))
					.put("mime", "application/octet-stream")
					.put("headers", Data.map()
						.put("Content-Disposition", "attachment; filename=\"" + filename + "\"")
						.put("content-encoding", null));
			})
			.url(ROOT + "/storage/{id}/file")
			.method("GET")
			;

		private static final Endpoint.Rest.Type storageFilePut = new Endpoint.Rest() { }
			.template()
			.summary("Upload storage file")
			.description("This endpoint uploads a file to a storage")
			.add(new Parameter("id")
				.summary("Id")
				.description("The storage id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("path")
				.summary("Path")
				.description("The file path")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("file")
				.summary("File")
				.description("The file content")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Storage.Type s = Registry.of(Storage.class).get(data.asString("id"));
				if( s == null || !s.type().startsWith("uniqorn.storage.") ) throw new HttpException(404, "Unknown storage");

				byte[] content;
				if( data.isMap("file") )
					content = bytes(data.get("file").asString("content"));
				else
					content = bytes(data.asString("file"));
				if( data.asString("id").equals(Constants.APP_STORAGE) )
				{
					// the same rule as on push decides whether the file is accepted, and where
					String asset = wwwAsset(data.asString("path"));
					GitRepo.Type repo = repo();
					commitWww(repo, () -> Bare.createFile(repo.store(), repo.root(), GitSync.www + "/" + asset, content,
						user.displayName() + " <" + user.name() + ">", "Update " + asset, null));
				}
				else
					s.put(storagePath(data.asString("path")), content);
				Manager.of(Logger.class).audit(Security.class, "Storage {} file {} written by {}", s.name(), data.asString("path"), user.name());

				return Data.map().put("success", true);
			})
			.url(ROOT + "/storage/{id}/file")
			.method("POST")
			;

		private static final Endpoint.Rest.Type storageFileDelete = new Endpoint.Rest() { }
			.template()
			.summary("Delete storage file")
			.description("This endpoint removes a file from a storage")
			.add(new Parameter("id")
				.summary("Id")
				.description("The storage id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("path")
				.summary("Path")
				.description("The file path")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				Storage.Type s = Registry.of(Storage.class).get(data.asString("id"));
				if( s == null || !s.type().startsWith("uniqorn.storage.") ) throw new HttpException(404, "Unknown storage");

				if( data.asString("id").equals(Constants.APP_STORAGE) )
				{
					// the same rule as on push decides which file is named
					String asset = wwwAsset(data.asString("path"));
					GitRepo.Type repo = repo();
					// only the files git holds are removed, a whole folder included: the files the endpoints wrote in the
					// app storage are not in the repository, and stay
					if( !commitWww(repo, () -> Bare.remove(repo.store(), repo.root(), GitSync.www + "/" + asset,
						user.displayName() + " <" + user.name() + ">", "Remove " + asset, null)) )
						throw new HttpException(404, "Not in the repository");
				}
				else
					s.remove(storagePath(data.asString("path")));
				Manager.of(Logger.class).audit(Security.class, "Storage {} path {} deleted by {}", s.name(), data.asString("path"), user.name());

				return Data.map().put("success", true);
			})
			.url(ROOT + "/storage/{id}/file")
			.method("DELETE")
			;

		// --- Database browsing ---

		private static final Endpoint.Rest.Type databaseTables = new Endpoint.Rest() { }
			.template()
			.summary("List database tables")
			.description("This endpoint returns the list of tables in a database")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				return d.tables();
			})
			.url(ROOT + "/database/{id}/tables")
			.method("GET")
			;

		private static final Endpoint.Rest.Type databaseColumns = new Endpoint.Rest() { }
			.template()
			.summary("Get table columns")
			.description("This endpoint returns the column definitions for a specific table")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("table")
				.summary("Table")
				.description("The table name")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				return d.columns(data.asString("table"));
			})
			.url(ROOT + "/database/{id}/columns")
			.method("GET")
			;

		private static final Endpoint.Rest.Type databaseQuery = new Endpoint.Rest() { }
			.template()
			.summary("Query database table")
			.description("This endpoint queries a database table with optional filters, sorting and pagination")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("table")
				.summary("Table")
				.description("The table name to query")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("filters")
				.summary("Filters")
				.description("A list of filter objects with column, op, and value properties")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_LIST)
				.optional(true))
			.add(new Parameter("orderBy")
				.summary("Order by")
				.description("The column name to sort by")
				.format(Parameter.Format.TEXT)
				.optional(true))
			.add(new Parameter("orderDir")
				.summary("Order direction")
				.description("The sort direction: ASC or DESC")
				.format(Parameter.Format.TEXT)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				// get schema and validate table (case-insensitive)
				Data schema = d.schema();
				String requestedTable = data.asString("table");
				String tableName = null;
				Data tableSchema = null;
				for( Data t : schema )
				{
					if( t.asString("name").equalsIgnoreCase(requestedTable) )
					{
						tableName = t.asString("name");
						tableSchema = t;
						break;
					}
				}
				if( tableSchema == null ) throw new HttpException(400, "Unknown table: " + requestedTable);

				// collect valid column names (lowercase key -> canonical name)
				java.util.Map<String, String> columnMap = new java.util.HashMap<>();
				for( Data col : tableSchema.get("columns") )
					columnMap.put(col.asString("name").toLowerCase(), col.asString("name"));

				// build WHERE clause
				StringBuilder where = new StringBuilder();
				List<Object> params = new ArrayList<>();

				if( !data.isEmpty("filters") )
				{
					Set<String> allowedOps = Set.of("=", "!=", "<", ">", "<=", ">=", "LIKE", "IS NULL", "IS NOT NULL");
					for( Data filter : data.get("filters") )
					{
						String canonical = columnMap.get(filter.asString("column").toLowerCase());
						String op = filter.asString("op");

						if( canonical == null ) throw new HttpException(400, "Unknown column: " + filter.asString("column"));
						if( !allowedOps.contains(op) ) throw new HttpException(400, "Invalid operator: " + op);

						if( where.length() > 0 ) where.append(" AND ");

						if( "IS NULL".equals(op) || "IS NOT NULL".equals(op) )
						{
							where.append(quoteIdentifier(d, canonical)).append(" ").append(op);
						}
						else
						{
							where.append(quoteIdentifier(d, canonical)).append(" ").append(op).append(" ?");
							params.add(filter.asString("value"));
						}
					}
				}

				String whereClause = where.length() > 0 ? " WHERE " + where.toString() : "";

				// build ORDER BY
				String orderClause = "";
				if( !data.isEmpty("orderBy") )
				{
					String canonical = columnMap.get(data.asString("orderBy").toLowerCase());
					if( canonical == null ) throw new HttpException(400, "Unknown order column: " + data.asString("orderBy"));
					String dir = data.isEmpty("orderDir") ? "ASC" : data.asString("orderDir");
					if( !"ASC".equals(dir) && !"DESC".equals(dir) ) dir = "ASC";
					orderClause = " ORDER BY " + quoteIdentifier(d, canonical) + " " + dir;
				}

				// data query
				Data rows = d.query("SELECT * FROM " + quoteIdentifier(d, tableName) + whereClause + orderClause, params.toArray());

				return Data.map().put("rows", rows).put("total", rows.size());
			})
			.url(ROOT + "/database/{id}/query")
			.method("POST")
			;

		private static final Endpoint.Rest.Type databaseInsertRow = new Endpoint.Rest() { }
			.template()
			.summary("Insert row")
			.description("This endpoint inserts a row into a database table")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("table")
				.summary("Table")
				.description("The table name")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("values")
				.summary("Values")
				.description("The column values as a JSON map")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				Data schema = d.schema();
				String requestedTable = data.asString("table");
				String tableName = null;
				Data tableSchema = null;
				for( Data t : schema )
				{
					if( t.asString("name").equalsIgnoreCase(requestedTable) ) { tableName = t.asString("name"); tableSchema = t; break; }
				}
				if( tableSchema == null ) throw new HttpException(400, "Unknown table: " + requestedTable);

				java.util.Map<String, String> columnMap = new java.util.HashMap<>();
				for( Data col : tableSchema.get("columns") )
					columnMap.put(col.asString("name").toLowerCase(), col.asString("name"));

				Data values = data.get("values");
				StringBuilder cols = new StringBuilder();
				StringBuilder placeholders = new StringBuilder();
				List<Object> params = new ArrayList<>();

				for( Map.Entry<String, Data> entry : values.entrySet() )
				{
					String canonical = columnMap.get(entry.getKey().toLowerCase());
					if( canonical == null ) throw new HttpException(400, "Unknown column: " + entry.getKey());
					if( cols.length() > 0 ) { cols.append(", "); placeholders.append(", "); }
					cols.append(quoteIdentifier(d, canonical));
					placeholders.append("?");
					params.add(entry.getValue().isNull() ? null : entry.getValue().asString());
				}

				if( params.isEmpty() ) throw new HttpException(400, "No values provided");

				d.query("INSERT INTO " + quoteIdentifier(d, tableName) + " (" + cols + ") VALUES (" + placeholders + ")", params.toArray());
				return Data.map().put("success", true);
			})
			.url(ROOT + "/database/{id}/row")
			.method("POST")
			;

		private static final Endpoint.Rest.Type databaseUpdateRow = new Endpoint.Rest() { }
			.template()
			.summary("Update row")
			.description("This endpoint updates a row in a database table by primary key")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("table")
				.summary("Table")
				.description("The table name")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("values")
				.summary("Values")
				.description("The column values to update as a JSON map")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(false))
			.add(new Parameter("keys")
				.summary("Keys")
				.description("The primary key values to identify the row as a JSON map")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				Data schema = d.schema();
				String requestedTable = data.asString("table");
				String tableName = null;
				Data tableSchema = null;
				for( Data t : schema )
				{
					if( t.asString("name").equalsIgnoreCase(requestedTable) ) { tableName = t.asString("name"); tableSchema = t; break; }
				}
				if( tableSchema == null ) throw new HttpException(400, "Unknown table: " + requestedTable);

				java.util.Map<String, String> columnMap = new java.util.HashMap<>();
				java.util.Map<String, String> primaryMap = new java.util.HashMap<>();
				for( Data col : tableSchema.get("columns") )
				{
					columnMap.put(col.asString("name").toLowerCase(), col.asString("name"));
					if( col.asBool("primary") ) primaryMap.put(col.asString("name").toLowerCase(), col.asString("name"));
				}

				// Build SET clause
				Data values = data.get("values");
				StringBuilder set = new StringBuilder();
				List<Object> params = new ArrayList<>();

				for( Map.Entry<String, Data> entry : values.entrySet() )
				{
					String canonical = columnMap.get(entry.getKey().toLowerCase());
					if( canonical == null ) throw new HttpException(400, "Unknown column: " + entry.getKey());
					if( set.length() > 0 ) set.append(", ");
					set.append(quoteIdentifier(d, canonical)).append(" = ?");
					params.add(entry.getValue().isNull() ? null : entry.getValue().asString());
				}

				if( params.isEmpty() ) throw new HttpException(400, "No values provided");

				// Build WHERE clause from primary keys
				Data keys = data.get("keys");
				StringBuilder where = new StringBuilder();

				for( Map.Entry<String, Data> entry : keys.entrySet() )
				{
					String canonical = primaryMap.get(entry.getKey().toLowerCase());
					if( canonical == null ) throw new HttpException(400, "Invalid key column: " + entry.getKey());
					if( where.length() > 0 ) where.append(" AND ");
					where.append(quoteIdentifier(d, canonical)).append(" = ?");
					params.add(entry.getValue().isNull() ? null : entry.getValue().asString());
				}

				if( where.length() == 0 ) throw new HttpException(400, "No primary key provided");

				d.query("UPDATE " + quoteIdentifier(d, tableName) + " SET " + set + " WHERE " + where, params.toArray());
				return Data.map().put("success", true);
			})
			.url(ROOT + "/database/{id}/row")
			.method("PUT")
			;

		private static final Endpoint.Rest.Type databaseDeleteRow = new Endpoint.Rest() { }
			.template()
			.summary("Delete row")
			.description("This endpoint deletes a row from a database table by primary key")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("table")
				.summary("Table")
				.description("The table name")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.add(new Parameter("keys")
				.summary("Keys")
				.description("The primary key values to identify the row as a JSON map")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				Data schema = d.schema();
				String requestedTable = data.asString("table");
				String tableName = null;
				Data tableSchema = null;
				for( Data t : schema )
				{
					if( t.asString("name").equalsIgnoreCase(requestedTable) ) { tableName = t.asString("name"); tableSchema = t; break; }
				}
				if( tableSchema == null ) throw new HttpException(400, "Unknown table: " + requestedTable);

				java.util.Map<String, String> primaryMap = new java.util.HashMap<>();
				for( Data col : tableSchema.get("columns") )
					if( col.asBool("primary") ) primaryMap.put(col.asString("name").toLowerCase(), col.asString("name"));

				Data keys = data.get("keys");
				StringBuilder where = new StringBuilder();
				List<Object> params = new ArrayList<>();

				for( Map.Entry<String, Data> entry : keys.entrySet() )
				{
					String canonical = primaryMap.get(entry.getKey().toLowerCase());
					if( canonical == null ) throw new HttpException(400, "Invalid key column: " + entry.getKey());
					if( where.length() > 0 ) where.append(" AND ");
					where.append(quoteIdentifier(d, canonical)).append(" = ?");
					params.add(entry.getValue().isNull() ? null : entry.getValue().asString());
				}

				if( where.length() == 0 ) throw new HttpException(400, "No primary key provided");

				d.query("DELETE FROM " + quoteIdentifier(d, tableName) + " WHERE " + where, params.toArray());
				return Data.map().put("success", true);
			})
			.url(ROOT + "/database/{id}/row")
			.method("DELETE")
			;

		private static final Endpoint.Rest.Type databaseExecute = new Endpoint.Rest() { }
			.template()
			.summary("Execute SQL")
			.description("This endpoint executes a raw SQL query on a database. Requires manager role.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("sql")
				.summary("SQL")
				.description("The SQL query to execute")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(10000))
			.create()
			.<Rest.Type>cast()
			.before((data, user) ->
			{
				if( !user.hasRole(Globals.ROLE_MANAGER) )
					throw new HttpException(403, "Manager role required");
			})
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				try
				{
					Data result = d.query(data.asString("sql"));
					return Data.map().put("result", result);
				}
				catch(Exception e)
				{
					return Data.map().put("error", e.getMessage());
				}
			})
			.url(ROOT + "/database/{id}/execute")
			.method("POST")
			;

		private static final Endpoint.Rest.Type databaseDropTable = new Endpoint.Rest() { }
			.template()
			.summary("Drop table")
			.description("This endpoint drops a table from a database. Requires manager role.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The database id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("table")
				.summary("Table")
				.description("The table name to drop")
				.format(Parameter.Format.TEXT)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.before((data, user) ->
			{
				if( !user.hasRole(Globals.ROLE_MANAGER) )
					throw new HttpException(403, "Manager role required");
			})
			.process(data ->
			{
				Database.Type d = Registry.of(Database.class).get(data.asString("id"));
				if( d == null || !d.type().startsWith("uniqorn.database.") ) throw new HttpException(404, "Unknown database");

				// Validate table exists in schema (case-insensitive)
				Data schema = d.schema();
				String requestedTable = data.asString("table");
				String tableName = null;
				for( Data t : schema )
				{
					if( t.asString("name").equalsIgnoreCase(requestedTable) )
					{
						tableName = t.asString("name");
						break;
					}
				}
				if( tableName == null ) throw new HttpException(400, "Unknown table: " + requestedTable);
				String quotedTable = quoteIdentifier(d, tableName);

				try
				{
					d.query("DROP TABLE " + quotedTable);
					return Data.map().put("success", true);
				}
				catch(Exception e)
				{
					throw new HttpException(500, e.getMessage());
				}
			})
			.url(ROOT + "/database/{id}/table")
			.method("DELETE")
			;
	}
}
