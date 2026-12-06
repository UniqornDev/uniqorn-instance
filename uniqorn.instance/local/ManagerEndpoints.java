package local;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import aeonics.Boot;
import aeonics.data.Data;
import aeonics.entity.Database;
import aeonics.entity.Entity;
import aeonics.entity.Registry;
import aeonics.entity.Step;
import aeonics.entity.Step.Origin;
import aeonics.entity.Storage;
import aeonics.http.Endpoint;
import aeonics.http.HttpException;
import aeonics.http.Endpoint.Rest;
import aeonics.manager.Config;
import aeonics.manager.Logger;
import aeonics.manager.Manager;
import aeonics.manager.Scheduler;
import aeonics.manager.Security;
import aeonics.manager.Snapshot;
import aeonics.entity.security.*;
import aeonics.template.Factory;
import aeonics.template.Parameter;
import aeonics.util.StringUtils;
import aeonics.util.Http;
import aeonics.util.Json;
import aeonics.util.Snapshotable.SnapshotMode;
import aeonics.util.Tuples.Tuple;
import aeonics.git.GitRepo;
import aeonics.git.Operations;
import uniqorn.Api;
import uniqorn.Workspace;
import uniqorn.internal.GitSync;
import uniqorn.internal.UniqornGitRepo;

@SuppressWarnings("unused")
public class ManagerEndpoints 
{
	static final String ROOT = "/api/manager";
	
	private ManagerEndpoints() { /* no instances */ }
	
	public static void register()
	{
		_System.register();
		_Role.register();
		_Group.register();
		_User.register();
		_Metrics.register();
		_Logs.register();
		_Git.register();
	}
	
	// ========================================
	//
	// SYSTEM
	//
	// ========================================
	
	private static class _System
	{
		private static void register() { }

		private static final Endpoint.Rest.Type safecodeSet = new Endpoint.Rest() { }
			.template()
			.summary("Set safe code execution")
			.description("This endpoint enables or disables code restrictions for the instance. When enabled (value=true, "
				+ "the default), published code is checked against a denylist of types at compile time. When disabled "
				+ "(value=false), published code may use any type. "
				+ "(Re)enabling code restrictions will reboots the instance to apply code constraints immediately.")
			.add(new Parameter("value")
				.summary("Safe")
				.description("True to enforce code restrictions (safe), false to lift them (unsafe).")
				.format(Parameter.Format.BOOLEAN)
				.rule(Parameter.Rule.BOOLEAN)
				.optional(false))
			.add(new Parameter("mfa")
				.summary("Second factor")
				.description("The second factor proof of the user, a map such as {\"code\": \"123456\"} for its current code.")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(false)
				.max(4096))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( !Manager.of(Security.class).confirm(user, data.get("mfa")) )
					throw new HttpException(400, "Invalid multifactor confirmation");

				synchronized(_System.class)
				{
					boolean value = data.asBool("value");
					if( value == Manager.of(Config.class).get(Api.class, "safecode").asBool() )
						return Data.map().put("success", true);

					String plan = Manager.of(Config.class).get(Api.class, "plan").asString();
					if( !value && !Constants.DEDICATED_PLANS.contains(plan) )
						throw new HttpException(403, "You may not lift code restrictions under current plan");

					Manager.of(Config.class).set(Api.class, "safecode", value);
					Manager.of(Logger.class).severe(Api.class, "Code restrictions {} by {}", value ? "ENABLED (safe)" : "DISABLED (unsafe)", user.name());
					Manager.of(Logger.class).audit(Security.class, "Code restrictions {} by {}", value ? "ENABLED (safe)" : "DISABLED (unsafe)", user.name());
					Manager.of(Snapshot.class).create("auto").await();

					if( value )
						Manager.of(Scheduler.class).in((time) -> { Boot.MAIN.interrupt(); }, 100);

					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/safecode")
			.method("POST")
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
		
		private static final Endpoint.Rest.Type roleCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create role")
			.description("This endpoint creates a security role")
			.add(new Parameter("name")
				.summary("Name")
				.description("The role name")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(_Role.class)
				{
					// the quota counts the roles of the customer, never the internal ones of the platform
					if( Registry.of(Role.class).filter(r -> !r.internal()).size() >= Manager.of(Config.class).get(Api.class, "roles").asInt() )
						throw new HttpException(429, "Maximum number of roles reached");
					
					if( Registry.of(Role.class).get(data.asString("name")) != null )
						throw new HttpException(400, "Duplicate role name");
					
					Role.Type role = Factory.of(Role.class).get(Role.class).create()
						.name(data.asString("name"));
					Manager.of(Logger.class).audit(Security.class, "Role {} created by {}", role.name(), user.name());
					
					return Data.map().put("id", role.id());
				}
			})
			.url(ROOT + "/role")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type roleUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update role")
			.description("This endpoint updates a security role")
			.add(new Parameter("id")
				.summary("Id")
				.description("The role id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("name")
				.summary("Name")
				.description("The role name")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(_Role.class)
				{
					Role.Type role = Registry.of(Role.class).get(data.asString("id"));
					if( role == null || role.internal() ) throw new HttpException(404, "Unknown role");
					
					if( !data.isEmpty("name") )
					{
						if( Registry.of(Role.class).get(data.asString("name")) != null &&  Registry.of(Role.class).get(data.asString("name")) != role )
							throw new HttpException(400, "Duplicate role name");
						role.name(data.asString("name"));
					}
					Manager.of(Logger.class).audit(Security.class, "Role {} updated by {}", role.name(), user.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/role/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type roleDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove role")
			.description("This endpoint removes a security role")
			.add(new Parameter("id")
				.summary("Id")
				.description("The role id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(_Role.class)
				{
					Role.Type role = Registry.of(Role.class).get(data.asString("id"));
					if( role == null || role.internal() ) throw new HttpException(404, "Unknown role");
					
					Registry.of(Role.class).remove(data.asString("id"));
					Manager.of(Logger.class).audit(Security.class, "Role {} deleted by {}", role.name(), user.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/role/{id}")
			.method("DELETE")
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
		
		private static final Endpoint.Rest.Type groupCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create group")
			.description("This endpoint creates a security group")
			.add(new Parameter("name")
				.summary("Name")
				.description("The group name")
				.format(Parameter.Format.TEXT)
				.optional(false)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(_Group.class)
				{
					// the quota counts the groups of the customer, never the internal ones of the platform
					if( Registry.of(Group.class).filter(g -> !g.internal()).size() >= Manager.of(Config.class).get(Api.class, "groups").asInt() )
						throw new HttpException(429, "Maximum number of groups reached");
					
					if( Registry.of(Group.class).get(data.asString("name")) != null )
						throw new HttpException(400, "Duplicate group name");
					
					Group.Type group = Factory.of(Group.class).get(Group.class).create()
						.name(data.asString("name"));
					Manager.of(Logger.class).audit(Security.class, "Group {} created by {}", group.name(), user.name());
					
					return Data.map().put("id", group.id());
				}
			})
			.url(ROOT + "/group")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type groupUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update group")
			.description("This endpoint updates a security group")
			.add(new Parameter("id")
				.summary("Id")
				.description("The group id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("name")
				.summary("Name")
				.description("The group name")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.max(50))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(_Group.class)
				{
					Group.Type group = Registry.of(Group.class).get(data.asString("id"));
					if( group == null || group.internal() ) throw new HttpException(404, "Unknown group");
					
					if( !data.isEmpty("name") )
					{
						if( Registry.of(Group.class).get(data.asString("name")) != null &&  Registry.of(Group.class).get(data.asString("name")) != group )
							throw new HttpException(400, "Duplicate group name");
						group.name(data.asString("name"));
					}
					Manager.of(Logger.class).audit(Security.class, "Group {} updated by {}", group.name(), user.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/group/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type groupDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove group")
			.description("This endpoint removes a security group")
			.add(new Parameter("id")
				.summary("Id")
				.description("The group id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				synchronized(_Group.class)
				{
					Group.Type group = Registry.of(Group.class).get(data.asString("id"));
					if( group == null || group.internal() ) throw new HttpException(404, "Unknown group");
					
					Registry.of(Group.class).remove(data.asString("id"));
					Manager.of(Logger.class).audit(Security.class, "Group {} deleted by {}", group.name(), user.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/group/{id}")
			.method("DELETE")
			;
	}
	
	// ========================================
	//
	// USER
	//
	// ========================================
	
	/**
	 * The login parameter of the user endpoints: the login is the name of the user, trimmed before its limits are checked
	 * @param optional whether the login may be left out
	 * @return the parameter
	 */
	static Parameter loginParameter(boolean optional)
	{
		return new Parameter("login")
			.summary("Login")
			.description("The user login name, trimmed")
			.format(Parameter.Format.TEXT)
			.optional(optional)
			.min(3)
			.max(50);
	}
	
	/**
	 * The login rule a trimmed login is checked against
	 */
	private static final Parameter LOGIN = loginParameter(false);
	
	/**
	 * Trims a login and checks it: the limits of the login parameter apply to the trimmed login, and it must not
	 * be the name of another user. The login is the name of the user, unique in any letter case.
	 * @param login the login
	 * @param user the user that takes it, or null for a new user
	 * @return the trimmed login
	 * @throws HttpException 400 if the trimmed login is invalid or another user has it
	 */
	static String checkLogin(String login, User.Type user)
	{
		login = login.strip();
		if( !LOGIN.validate(Data.of(login)) ) throw new HttpException(400, "Invalid user login");
		User.Type holder = Registry.of(User.class).get(login);
		if( holder != null && holder != user ) throw new HttpException(400, "Duplicate user login");
		return login;
	}
	
	private static class _User
	{
		private static void register() { }
		
		/**
		 * Updates the name and the display name of a user through its template, which refuses a name another user has.
		 * @param user the user
		 * @param data the name and parameters to change
		 * @throws HttpException 400 if the change is refused
		 */
		private static void update(User.Type user, Data data)
		{
			try { Factory.of(User.class).get(User.class).update(data, user); }
			catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
		}
		
		private static final Endpoint.Rest.Type userCreate = new Endpoint.Rest() { }
			.template()
			.summary("Create user")
			.description("This endpoint creates a security user")
			.add(loginParameter(true))
			.add(new Parameter("name")
				.summary("Display name")
				.description("The user display name")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.max(100))
			.add(new Parameter("type")
				.summary("Type")
				.description("The user type")
				.format(Parameter.Format.TEXT)
				.rule((v) -> v.equals("consumer") || v.equals("manager") || v.equals("contributor") )
				.values("consumer", "manager", "contributor")
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					// a login that is sent is trimmed and checked, a generated one is not
					if( !data.isEmpty("login") )
						data.put("login", checkLogin(data.asString("login"), null));
					
					if( data.asString("type").equals("consumer") )
					{
						if( Registry.of(User.class).filter(u -> u.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER)).size() >= Manager.of(Config.class).get(Api.class, "consumers").asInt() )
							throw new HttpException(429, "Maximum number of consumer users reached");
						
						// consumer have random login if not defined explicitly
						if( data.isEmpty("login") )
							data.put("login", Manager.of(Security.class).randomHash());
					}
					else
					{
						if( data.isEmpty("login") )
							throw new HttpException(400, "Login cannot be empty");
						
						if( Registry.of(User.class).filter(u -> !u.hasRole(Role.SUPERADMIN) && (u.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) || u.hasRole(uniqorn.internal.Globals.ROLE_CONTRIBUTOR))).size() >= Manager.of(Config.class).get(Api.class, "users").asInt() )
							throw new HttpException(429, "Maximum number of users reached");
					}
					
					User.Type user;
					try
					{
						user = Factory.of(User.class).get(User.class).create(Data.map()
							.put("name", data.asString("login"))
							.put("parameters", Data.map().put("display_name", data.isEmpty("name") ? null : data.asString("name"))));
					}
					catch(IllegalArgumentException e) { throw new HttpException(400, e.getMessage()); }
					
					if( data.asString("type").equals("consumer") )
						user.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_CONSUMER)).addRelation("groups", Group.USERS);
					else if( data.asString("type").equals("contributor") )
						user.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_CONTRIBUTOR)).addRelation("groups", Group.USERS);
					else if( data.asString("type").equals("manager") )
						user.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_MANAGER)).addRelation("groups", Group.USERS);
					Manager.of(Logger.class).audit(Security.class, "User {} created as {} by {}", user.name(), data.asString("type"), caller.name());
					
					return Data.map().put("id", user.id());
				}
			})
			.url(ROOT + "/user")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type userUpdate = new Endpoint.Rest() { }
			.template()
			.summary("Update user")
			.description("This endpoint updates a security user")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(loginParameter(true))
			.add(new Parameter("name")
				.summary("Display name")
				.description("The user display name")
				.format(Parameter.Format.TEXT)
				.optional(true)
				.max(100))
			.add(new Parameter("type")
				.summary("Type")
				.description("The user type")
				.format(Parameter.Format.TEXT)
				.rule((v) -> v.isEmpty() || v.equals("manager") || v.equals("contributor") )
				.values("manager", "contributor")
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					// the superadmin is unknown to managers
					if( user == null || user.internal() || user.hasRole(Role.SUPERADMIN) ) throw new HttpException(404, "Unknown user");
					
					if( !data.isEmpty("login") && (user.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) || user.hasRole(uniqorn.internal.Globals.ROLE_CONTRIBUTOR)) )
					{
						update(user, Data.map().put("name", checkLogin(data.asString("login"), user)));
					}
					
					if( !data.isEmpty("type") && (user.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) || user.hasRole(uniqorn.internal.Globals.ROLE_CONTRIBUTOR)) )
					{
						// check for last manager, the superadmin is not counted
						if( user.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) &&
							!data.asString("type").equals("manager") && 
							Registry.of(User.class).filter(u -> !u.hasRole(Role.SUPERADMIN) && u.hasRole(uniqorn.internal.Globals.ROLE_MANAGER)).size() == 1 )
							throw new HttpException(400, "Cannot change level of last manager");
						
						user.removeRelation("roles", uniqorn.internal.Globals.ROLE_MANAGER);
						user.removeRelation("roles", uniqorn.internal.Globals.ROLE_CONTRIBUTOR);
						
						if( data.asString("type").equals("contributor") )
							user.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_CONTRIBUTOR));
						else if( data.asString("type").equals("manager") )
							user.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_MANAGER));
					}
					
					if( !data.isEmpty("name") )
						update(user, Data.map().put("parameters", Data.map().put("display_name", data.asString("name"))));
					Manager.of(Logger.class).audit(Security.class, "User {} updated by {}", user.name(), caller.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type userDelete = new Endpoint.Rest() { }
			.template()
			.summary("Remove user")
			.description("This endpoint removes a security user")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					// the superadmin is unknown to managers
					if( user == null || user.internal() || user.hasRole(Role.SUPERADMIN) ) return Data.map().put("success", true);
					
					// check for last manager, the superadmin is not counted
					if( user.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) && Registry.of(User.class).filter(u -> !u.hasRole(Role.SUPERADMIN) && u.hasRole(uniqorn.internal.Globals.ROLE_MANAGER)).size() == 1 )
						throw new HttpException(400, "Cannot remove the last manager");
					
					Registry.of(User.class).remove(user);
					Manager.of(Logger.class).audit(Security.class, "User {} deleted by {}", user.name(), caller.name());
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}")
			.method("DELETE")
			;
			
		private static final Endpoint.Rest.Type userGroups = new Endpoint.Rest() { }
			.template()
			.summary("Set user groups")
			.description("This endpoint sets the security groups associated with a consumer user")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("groups")
				.summary("Groups")
				.description("The list of groups")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_LIST)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					user.clearRelation("groups");
					for( Data name : data.get("groups") )
					{
						Group.Type g = Registry.of(Group.class).get(name.asString());
						if( g != null && !g.internal() )
							user.addRelation("groups", g);
					}
					Manager.of(Logger.class).audit(Security.class, "User {} groups set by {}", user.name(), caller.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}/groups")
			.method("PUT")
			;
		
		private static final Endpoint.Rest.Type userRoles = new Endpoint.Rest() { }
			.template()
			.summary("Set user roles")
			.description("This endpoint sets the security roles associated with a consumer user")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("roles")
				.summary("Roles")
				.description("The list of roles")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_LIST)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					user.clearRelation("roles");
					
					// CAUTION : we need to re-set the ROLE_CONSUMER !
					user.addRelation("roles", Registry.of(Role.class).get(uniqorn.internal.Globals.ROLE_CONSUMER));
					
					for( Data name : data.get("roles") )
					{
						Role.Type r = Registry.of(Role.class).get(name.asString());
						if( r != null && !r.internal() )
							user.addRelation("roles", r);
					}
					Manager.of(Logger.class).audit(Security.class, "User {} roles set by {}", user.name(), caller.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}/roles")
			.method("PUT")
			;
			
		private static final Endpoint.Rest.Type userKey = new Endpoint.Rest() { }
			.template()
			.summary("Get user key")
			.description("This endpoint returns the bearer token of a consumer user")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					Collection<Token> tokens = Manager.of(Security.class).listTokens(user);
					String value = tokens.stream().findFirst().map(t -> t.value()).orElse(null);
					// the value is a credential: who read it is kept
					if( value != null )
						Manager.of(Logger.class).audit(Security.class, "User {} key read by {}", user.name(), caller.name());
					
					return Data.map().put("token", value);
				}
			})
			.url(ROOT + "/user/{id}/key")
			.method("GET")
			;
			
		private static final Endpoint.Rest.Type userAnonymize = new Endpoint.Rest() { }
			.template()
			.summary("Anonymize user")
			.description("This endpoint anonymizes a consumer user by assigning a random user name and prevent login")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					update(user, Data.map().put("name", Manager.of(Security.class).randomHash()));
					
					// find the local provider
					Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
					if( provider != null )
						provider.leave(user);
					Manager.of(Logger.class).audit(Security.class, "User {} anonymized by {}", user.id(), caller.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}/anonymize")
			.method("POST")
			;
			
		private static final Endpoint.Rest.Type userEnable = new Endpoint.Rest() { }
			.template()
			.summary("Enable user")
			.description("This endpoint enables a consumer user to login by assigning a user name and generating a password")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(loginParameter(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					update(user, Data.map().put("name", checkLogin(data.asString("login"), user)));
					
					// find the local provider
					Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
					if( provider == null ) throw new HttpException(500, "Security provider unavailable");
					
					if( provider.supports(user.name()) ) throw new HttpException(400, "User is already enabled");
					
					String password = Manager.of(Security.class).randomHash();
					provider.join(Data.map().put("password", password).put("username", user.name()), user);
					Manager.of(Logger.class).audit(Security.class, "User {} enabled by {}", user.name(), caller.name());
					
					return Data.map().put("password", password);
				}
			})
			.url(ROOT + "/user/{id}/enable")
			.method("POST")
			;
		
		private static final Endpoint.Rest.Type userReset = new Endpoint.Rest() { }
			.template()
			.summary("Password reset")
			.description("This endpoint performs a password reset and second factor reset on the target user. All user tokens are invalidated.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					// the superadmin is unknown to managers
					if( user == null || user.internal() || user.hasRole(Role.SUPERADMIN) ) throw new HttpException(404, "Unknown user");
					if( !user.hasRole(uniqorn.internal.Globals.ROLE_CONTRIBUTOR) && 
						!user.hasRole(uniqorn.internal.Globals.ROLE_MANAGER) &&
						!user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");

					// find the local provider
					Provider.Type provider = Registry.of(Provider.class).get(p -> p.type().equals(StringUtils.toLowerCase(Provider.Local.class)));
					if( provider == null ) throw new HttpException(500, "Security provider unavailable");
					
					// leave and rejoin
					provider.leave(user);
					String password = Manager.of(Security.class).randomHash();
					provider.join(Data.map().put("password", password).put("username", user.name()), user);
					
					// invalidate all tokens
					Manager.of(Security.class).clearTokens(user);
					
					// remove the second factors
					for( Multifactor.Type m : Registry.of(Multifactor.class) )
						m.forget(user);
					Manager.of(Logger.class).audit(Security.class, "User {} password and second factors reset by {}", user.name(), caller.name());
					
					return Data.map().put("password", password);
				}
			})
			.url(ROOT + "/user/{id}/password")
			.method("PATCH")
			;
		
		private static final Endpoint.Rest.Type userTag = new Endpoint.Rest() { }
			.template()
			.summary("Set or unset a tag on the user")
			.description("This endpoint can be used to set a tag attribute on a consumer user. If the tag value is empty, it is unset.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("tag")
				.summary("Tag")
				.description("The tag name")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ALPHANUM)
				.max(30).min(1)
				.optional(false))
			.add(new Parameter("value")
				.summary("Value")
				.description("The tag value")
				.format(Parameter.Format.TEXT)
				.max(512).min(0)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					Data attributes = user.valueOf("attributes");
					if( !attributes.isMap() ) attributes = Data.map();
					
					if( data.isEmpty("value") )
						attributes.remove(data.asString("tag"));
					else
						attributes.put(data.asString("tag"), data.get("value"));
					user.parameter("attributes", attributes);
					Manager.of(Logger.class).audit(Security.class, "User {} tag {} set by {}", user.name(), data.asString("tag"), caller.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}/tag")
			.method("POST")
			;

		private static final Endpoint.Rest.Type userTags = new Endpoint.Rest() { }
			.template()
			.summary("Set all tags on the user")
			.description("This endpoint replaces the full set of tag attributes on a consumer user. Any tag not present in the submitted object is removed. Tag keys must be alphanumeric, 1-30 chars; values are text, up to 512 chars.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.add(new Parameter("tags")
				.summary("Tags")
				.description("The full map of tag name to tag value. Pass an empty object to clear all tags.")
				.format(Parameter.Format.JSON)
				.rule(Parameter.Rule.JSON_MAP)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");

					Data tags = data.get("tags");
					for( Map.Entry<String, Data> entry : tags.entrySet() )
					{
						String key = entry.getKey();
						if( key == null || key.length() < 1 || key.length() > 30 ) throw new HttpException(400, "Invalid tag name");
						if( !StringUtils.isAlphaNum(key, true) ) throw new HttpException(400, "Invalid tag name");
						if( entry.getValue().asString().length() > 512 ) throw new HttpException(400, "Tag value too long");
					}

					Data attributes = Data.map();
					for( Map.Entry<String, Data> entry : tags.entrySet() )
						attributes.put(entry.getKey(), entry.getValue().asString());
					user.parameter("attributes", attributes);
					Manager.of(Logger.class).audit(Security.class, "User {} tags set by {}", user.name(), caller.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/user/{id}/tags")
			.method("PUT")
			;

		private static final Endpoint.Rest.Type userRotate = new Endpoint.Rest() { }
			.template()
			.summary("Rotate user key")
			.description("This endpoint rotates the bearer token of a consumer user. All previous keys are invalidated.")
			.add(new Parameter("id")
				.summary("Id")
				.description("The user id")
				.format(Parameter.Format.TEXT)
				.rule(Parameter.Rule.ID)
				.optional(false))
			.create()
			.<Rest.Type>cast()
			.process((data, caller) ->
			{
				synchronized(_User.class)
				{
					User.Type user = Registry.of(User.class).get(data.asString("id"));
					if( user == null || user.internal() || !user.hasRole(uniqorn.internal.Globals.ROLE_CONSUMER) ) throw new HttpException(404, "Unknown user");
					
					Manager.of(Security.class).clearTokens(user);
					Token token = Manager.of(Security.class).generateToken(user, -1, true, "http", "topic", "mcp");
					Manager.of(Logger.class).audit(Security.class, "Token of {} rotated by {}", user.name(), caller.name());
					
					return Data.map().put("token", token.value());
				}
			})
			.url(ROOT + "/user/{id}/key")
			.method("PATCH")
			;
	}
	
	// ========================================
	//
	// METRICS
	//
	// ========================================
	
	private static class _Metrics
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type metricsClear = new Endpoint.Rest() { }
			.template()
			.summary("Clear metrics")
			.description("This endpoint removes all metrics before a given date.")
			.add(new Parameter("until")
				.summary("Date")
				.description("The date timestamp in milliseconds (exclusive). Hours and smaller units are ignored as if they were zero.")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				Metrics.clear(data.asLong("until"));
				Manager.of(Logger.class).info(Api.class, "Metrics cleared by " + user.name());
				Manager.of(Logger.class).audit(Security.class, "Metrics cleared by {}", user.name());

				return Data.map().put("success", true);
			})
			.url(ROOT + "/metrics")
			.method("DELETE")
			;
		
		private static final Endpoint.Rest.Type metricsDownload = new Endpoint.Rest() { }
			.template()
			.summary("Download metrics")
			.description("This endpoint returns a zip file of metrics between two dates, with one JSON lines file of minute slots per day.")
			.add(new Parameter("from")
				.summary("From")
				.description("The start date timestamp in milliseconds (inclusive). Hours and smaller units are ignored as if they were zero.")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.add(new Parameter("to")
				.summary("To")
				.description("The end date timestamp in milliseconds (inclusive). Hours and smaller units are ignored as if they were zero.")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				long from = data.asLong("from");
				long to = data.asLong("to");
				if( from > to ) throw new HttpException(400, "Invalid date range");

				ByteArrayOutputStream file = new ByteArrayOutputStream();
				try( ZipOutputStream zip = new ZipOutputStream(file) )
				{
					Metrics.download(from, to, zip);
					zip.finish();
				}

				return Data.map()
					.put("isHttpResponse", true)
					.put("code", 200)
					.put("body", new String(file.toByteArray(), StandardCharsets.ISO_8859_1))
					.put("mime", "application/zip")
					.put("headers", Data.map().put("Content-Disposition", "attachment; filename=\"metrics.zip\""));
			})
			.url(ROOT + "/metrics/download")
			.method("GET")
			;
		
		private static final Endpoint.Rest.Type metricsFetch = new Endpoint.Rest() { }
			.template()
			.summary("Fetch metrics")
			.description("This endpoint returns the metric slots overlapping two dates: one slot per minute for ranges up to 48 hours, one per hour beyond.")
			.add(new Parameter("from")
				.summary("From")
				.description("The start date timestamp in milliseconds (inclusive).")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.add(new Parameter("to")
				.summary("To")
				.description("The end date timestamp in milliseconds (inclusive).")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				long from = data.asLong("from");
				long to = data.asLong("to");
				if( from > to ) throw new HttpException(400, "Invalid date range");
				if( (to - from) > 8640000000L ) throw new HttpException(400, "Date range too large. Max 100 days.");

				return Metrics.read(from, to);
			})
			.url(ROOT + "/metrics")
			.method("GET")
			;
	}

	// ========================================
	//
	// LOGS
	//
	// ========================================
	
	private static class _Logs
	{
		private static void register() { }
		
		private static final Endpoint.Rest.Type logsClear = new Endpoint.Rest() { }
			.template()
			.summary("Clear logs")
			.description("This endpoint removes all logs before a given date.")
			.add(new Parameter("until")
				.summary("Date")
				.description("The date timestamp in milliseconds (exclusive). Hours and smaller units are ignored as if they were zero.")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				synchronized(_Logs.class)
				{
					long from = data.asLong("until");
					ZonedDateTime time = Instant.ofEpochMilli(from).atZone(ZoneOffset.UTC);
					String ref = String.format("%04d", time.getYear()) + "-" + 
						String.format("%02d", time.getMonthValue()) + "-" + 
						String.format("%02d", time.getDayOfMonth());
					
					Storage.Type s = Constants.rootStorage();
					
					Collection<String> files = s.tree(Manager.of(Config.class).get(Api.class, "logs").asString() + "/");
					for( String file : files )
					{
						if( file.endsWith("/") ) continue;
						int dot = file.indexOf(".");
						if( dot <= 0 ) continue;
						if( ref.compareTo(file.substring(0, dot)) > 0 )
						{
							if( file.endsWith(".log") )
								s.put(Manager.of(Config.class).get(Api.class, "logs").asString() + "/" + file, "");
							else
								s.remove(Manager.of(Config.class).get(Api.class, "logs").asString() + "/" + file);
						}
					}
					Manager.of(Logger.class).info(Api.class, "Logs cleared by " + user.name());
					Manager.of(Logger.class).audit(Security.class, "Logs cleared by {}", user.name());
					
					return Data.map().put("success", true);
				}
			})
			.url(ROOT + "/logs")
			.method("DELETE")
			;
		
		private static final Endpoint.Rest.Type logsDownload = new Endpoint.Rest() { }
			.template()
			.summary("Download logs")
			.description("This endpoint returns a zip file of logs between two dates.")
			.add(new Parameter("from")
				.summary("From")
				.description("The start date timestamp in milliseconds (inclusive). Hours and smaller units are ignored as if they were zero.")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.add(new Parameter("to")
				.summary("To")
				.description("The end date timestamp in milliseconds (inclusive). Hours and smaller units are ignored as if they were zero.")
				.format(Parameter.Format.NUMBER)
				.optional(false)
				.max(20))
			.create()
			.<Rest.Type>cast()
			.process(data ->
			{
				if( Manager.of(Config.class).get(Api.class, "plan").asString().equals(Constants.PLAN_TRIAL) )
					throw new HttpException(429, "Not available in current plan");
				
				synchronized(_Logs.class)
				{
					long from = data.asLong("from");
					ZonedDateTime time_from = Instant.ofEpochMilli(from).atZone(ZoneOffset.UTC);
					String ref_from = String.format("%04d", time_from.getYear()) + "-" + 
						String.format("%02d", time_from.getMonthValue()) + "-" + 
						String.format("%02d", time_from.getDayOfMonth());
					
					long to = data.asLong("to");
					ZonedDateTime time_to = Instant.ofEpochMilli(to).atZone(ZoneOffset.UTC);
					String ref_to = String.format("%04d", time_to.getYear()) + "-" + 
						String.format("%02d", time_to.getMonthValue()) + "-" + 
						String.format("%02d", time_to.getDayOfMonth());
					
					if( from > to ) throw new HttpException(400, "Invalid date range");
					
					Storage.Type s = Constants.rootStorage();
					
					ByteArrayOutputStream file = new ByteArrayOutputStream();
					try( ZipOutputStream zip = new ZipOutputStream(file) )
					{
						Collection<String> files = s.tree(Manager.of(Config.class).get(Api.class, "logs").asString() + "/");
						for( String f : files )
						{
							if( f.endsWith("/") ) continue;
							int dot = f.indexOf(".");
							if( dot <= 0 ) continue;
							String date = f.substring(0, dot);
							if( ref_from.compareTo(date) > 0 ) continue;
							if( ref_to.compareTo(date) < 0 ) continue;
							
							if( f.endsWith(".log") )
							{
								zip.putNextEntry(new ZipEntry(f));
								zip.write(s.get(Manager.of(Config.class).get(Api.class, "logs").asString() + "/" + f));
							}
							else if( f.endsWith(".zip") )
							{
								try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(s.get(Manager.of(Config.class).get(Api.class, "logs").asString() + "/" + f))))
								{
									ZipEntry e = zin.getNextEntry();
									zip.putNextEntry(new ZipEntry(date + ".log"));
									zin.transferTo(zip);
								}
							}
						}
						zip.finish();
						
						return Data.map()
							.put("isHttpResponse", true)
							.put("code", 200)
							.put("body", new String(file.toByteArray(), StandardCharsets.ISO_8859_1))
							.put("mime", "application/zip")
							.put("headers", Data.map().put("Content-Disposition", "attachment; filename=\"logs.zip\""));
					}
				}
			})
			.url(ROOT + "/logs/download")
			.method("GET")
			;
	}

	// ========================================
	//
	// GIT
	//
	// ========================================

	private static class _Git
	{
		private static void register() { }

		private static final Endpoint.Rest.Type flatten = new Endpoint.Rest() { }
			.template()
			.summary("Compact git history")
			.description("This endpoint removes the git history older than the given depth from every branch and tag. "
				+ "Retained commits keep their identity so existing clones and other instances can still push. "
				+ "The working tree is unchanged.")
			.add(new Parameter("depth")
				.summary("Depth")
				.description("The number of commits to keep from each branch and tag (default 1). "
					+ "Zero keeps the complete history and only removes unreachable objects.")
				.format(Parameter.Format.NUMBER)
				.optional(true))
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				int depth = data.isEmpty("depth") ? 1 : data.asInt("depth");
				if( depth < 0 ) throw new HttpException(400, "Invalid depth");

				GitRepo.Type repo = Constants.gitRepo();
				try
				{
					int removed = Operations.prune(repo.store(), repo.root(), depth);
					Manager.of(Logger.class).audit(Security.class, "Git history flattened to depth {} by {}", depth, user.name());
					return Data.map().put("success", true).put("removed", removed);
				}
				catch(Exception e)
				{
					throw new HttpException(500, e.getMessage());
				}
			})
			.url(ROOT + "/git/flatten")
			.method("POST")
			;

		private static final Endpoint.Rest.Type reset = new Endpoint.Rest() { }
			.template()
			.summary("Reset git repository")
			.description("This endpoint wipes and reinitializes the git repository. All endpoint code is permanently deleted.")
			.create()
			.<Rest.Type>cast()
			.process((data, user) ->
			{
				UniqornGitRepo.Type repo = Constants.gitRepo();
				try
				{
					Operations.reset(repo.store(), repo.root(), repo.branch());

					Registry.of(uniqorn.Endpoint.class).clear();
					Registry.of(Workspace.class).clear();

					Storage.Type appStore = Registry.of(Storage.class).get(Constants.APP_STORAGE);
					if( appStore != null )
					{
						appStore.remove("");
						// Re-extract www files from the re-initialized repo
						for( String path : aeonics.git.Bare.list(repo.store(), repo.root(), null) )
						{
							// the same rule as on push decides which files are extracted, and where
							String asset = GitSync.assetPath(path);
							if( asset != null )
							{
								byte[] content = aeonics.git.Bare.file(repo.store(), repo.root(), path);
								if( content != null ) appStore.put(asset, content);
							}
						}
					}
					Manager.of(Logger.class).audit(Security.class, "Git repository reset by {}", user.name());

					return Data.map().put("success", true);
				}
				catch(Exception e)
				{
					throw new HttpException(500, e.getMessage());
				}
			})
			.url(ROOT + "/git/reset")
			.method("POST")
			;
	}
}
